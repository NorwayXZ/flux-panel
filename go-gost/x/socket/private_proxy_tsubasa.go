package socket

import (
	"archive/tar"
	"compress/gzip"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const tsubasaRuntimeVersion = "312.25"

var tsubasaArchiveSHA256 = map[string]string{
	"tsubasa-312.25-linux-amd64.tar.gz": "8d092ed65d06c7b0ef5d9749bd3439c754ae856cfbf5171e6910690465b9977f",
	"tsubasa-312.25-linux-arm64.tar.gz": "42a0d4b6fc53862b5e122a4dc17b67c4bcbc466d3f49aacefb504b6519dba672",
}

var yamabikoArchiveSHA256 = map[string]string{
	"yamabiko-312.25-linux-amd64.tar.gz": "0a64c63fb0a39f3111e9b1ee84e5338de01bac38f0a60cdf50968acb76a1a875",
	"yamabiko-312.25-linux-arm64.tar.gz": "6e996da028a6dc513ecb57e3a0df61e8ddeddce0f38eb9d46e0c08c161a317e3",
}

type tsubasaControlUser struct {
	Name            string `json:"name"`
	BytesFromClient int64  `json:"bytes_from_client"`
	BytesToClient   int64  `json:"bytes_to_client"`
}

func (m *privateProxyRuntimeManager) tsubasaBinaryPath() string {
	name := "tsubasa-tun-" + tsubasaRuntimeVersion
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	return filepath.Join(m.directory, name)
}

func (m *privateProxyRuntimeManager) yamabikoBinaryPath() string {
	name := "yamabiko-" + tsubasaRuntimeVersion
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	return filepath.Join(m.directory, name)
}

func tsubasaInterfaceName(name string) string {
	checksum := sha256.Sum256([]byte(name))
	return fmt.Sprintf("cnts%x", checksum[:5])
}

func defaultTsubasaAddresses(name string) (string, string) {
	hash := sha256.Sum256([]byte(name))
	subnet := int(hash[0])%254 + 1
	return fmt.Sprintf("10.67.%d.1/24", subnet), fmt.Sprintf("10.67.%d.0/24", subnet)
}

func parseTsubasaSubnetOctet(cidr string) (int, bool) {
	ip, _, err := net.ParseCIDR(strings.TrimSpace(cidr))
	if err != nil || ip == nil {
		return 0, false
	}
	v4 := ip.To4()
	if v4 == nil || v4[0] != 10 || v4[1] != 67 || v4[2] < 1 || v4[2] > 254 {
		return 0, false
	}
	return int(v4[2]), true
}

func (m *privateProxyRuntimeManager) availableTsubasaAddresses(name string) (string, string, error) {
	used := make(map[int]bool)
	entries, _ := os.ReadDir(m.directory)
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".state.json") {
			continue
		}
		stateName := strings.TrimSuffix(entry.Name(), ".state.json")
		if stateName == name {
			continue
		}
		state, err := m.readState(stateName)
		if err != nil || state.ProxyType != "tsubasa" {
			continue
		}
		if octet, ok := parseTsubasaSubnetOctet(state.ServerAddress); ok {
			used[octet] = true
		} else if octet, ok := parseTsubasaSubnetOctet(state.ClientAddress); ok {
			used[octet] = true
		}
	}
	hash := sha256.Sum256([]byte(name))
	start := int(hash[0]) % 254
	for offset := 0; offset < 254; offset++ {
		subnet := (start+offset)%254 + 1
		if used[subnet] {
			continue
		}
		return fmt.Sprintf("10.67.%d.1/24", subnet), fmt.Sprintf("10.67.%d.0/24", subnet), nil
	}
	return "", "", errors.New("no private subnet is available for Tsubasa runtime")
}

func tsubasaServerArgs(state privateProxyRuntimeState) []string {
	listen := fmt.Sprintf(":%d", state.ListenPort)
	if strings.TrimSpace(state.BindIP) != "" {
		listen = net.JoinHostPort(strings.TrimSpace(state.BindIP), strconv.Itoa(state.ListenPort))
	}
	args := []string{
		"-mode", "server",
		"-listen", listen,
		"-tun", tsubasaInterfaceName(state.Name),
		"-tun-addr", state.ServerAddress,
		"-gateway",
		"-fec",
		"-streams",
		"-multi",
		"-control", fmt.Sprintf("127.0.0.1:%d", state.ControllerPort),
	}
	if server := strings.TrimSpace(state.HandshakeServer); server != "" {
		args = append(args, "-look-site", net.JoinHostPort(server, "443"))
	}
	return args
}

func tsubasaCommandEnv(password string) []string {
	base := os.Environ()
	env := make([]string, 0, len(base)+1)
	for _, entry := range base {
		if strings.HasPrefix(entry, "TSUBASA_PASSWORD=") {
			continue
		}
		env = append(env, entry)
	}
	return append(env, "TSUBASA_PASSWORD="+password)
}

func (m *privateProxyRuntimeManager) ensureTsubasaRunning(state privateProxyRuntimeState) error {
	m.mu.Lock()
	if cmd := m.processes[state.Name]; cmd != nil && processAlive(cmd) {
		m.mu.Unlock()
		return nil
	}
	m.mu.Unlock()
	changed := false
	if state.ControllerPort < 1 {
		controllerPort, err := m.availableControllerPort(state.Name)
		if err != nil {
			return err
		}
		state.ControllerPort = controllerPort
		changed = true
	}
	if strings.TrimSpace(state.ServerAddress) == "" || strings.TrimSpace(state.ClientAddress) == "" {
		serverAddr, clientAddr, err := m.availableTsubasaAddresses(state.Name)
		if err != nil {
			return err
		}
		state.ServerAddress = serverAddr
		state.ClientAddress = clientAddr
		changed = true
	}
	if changed {
		if err := m.writeStateAndConfig(state); err != nil {
			return fmt.Errorf("update Tsubasa runtime state: %w", err)
		}
	}
	if err := m.ensureTsubasaBinary(); err != nil {
		return err
	}
	logFile, err := os.OpenFile(m.logPath(state.Name), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
	if err != nil {
		return fmt.Errorf("open Tsubasa runtime log: %w", err)
	}
	cmd := exec.Command(m.tsubasaBinaryPath(), tsubasaServerArgs(state)...)
	cmd.Env = tsubasaCommandEnv(state.Password)
	cmd.Stdout = logFile
	cmd.Stderr = logFile
	if err := cmd.Start(); err != nil {
		logFile.Close()
		return fmt.Errorf("start tsubasa runtime: %w", err)
	}
	logFile.Close()
	m.mu.Lock()
	m.processes[state.Name] = cmd
	delete(m.stopping, state.Name)
	m.mu.Unlock()
	go m.watch(state.Name, cmd)
	if err := waitForTsubasaControl(state.ControllerPort, cmd, 5*time.Second); err != nil {
		_ = cmd.Process.Kill()
		return fmt.Errorf("tsubasa runtime did not become ready: %w%s", err, tailRuntimeLog(m.logPath(state.Name)))
	}
	return nil
}

func waitForTsubasaControl(port int, cmd *exec.Cmd, timeout time.Duration) error {
	client := &http.Client{Timeout: 350 * time.Millisecond}
	endpoint := fmt.Sprintf("http://127.0.0.1:%d/v1/users", port)
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if !processAlive(cmd) {
			return errors.New("process exited during startup")
		}
		response, err := client.Get(endpoint)
		if err == nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 64*1024))
			response.Body.Close()
			if response.StatusCode == http.StatusOK {
				return nil
			}
		}
		time.Sleep(100 * time.Millisecond)
	}
	return errors.New("control listener timeout")
}

func tailRuntimeLog(path string) string {
	data, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	trimmed := strings.TrimSpace(ansiEscape.ReplaceAllString(string(data), ""))
	if trimmed == "" {
		return ""
	}
	lines := strings.Split(trimmed, "\n")
	if len(lines) > 3 {
		lines = lines[len(lines)-3:]
	}
	return "; log: " + strings.Join(lines, " | ")
}

func (m *privateProxyRuntimeManager) tsubasaTraffic(state privateProxyRuntimeState) (privateProxyRuntimeTraffic, error) {
	if state.ControllerPort < 1 {
		return privateProxyRuntimeTraffic{}, errors.New("Tsubasa runtime traffic endpoint is unavailable; restart the runtime after upgrading Agent")
	}
	client := &http.Client{Timeout: 3 * time.Second}
	response, err := client.Get(fmt.Sprintf("http://127.0.0.1:%d/v1/users", state.ControllerPort))
	if err != nil {
		return privateProxyRuntimeTraffic{}, fmt.Errorf("read Tsubasa runtime traffic: %w", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return privateProxyRuntimeTraffic{}, fmt.Errorf("Tsubasa runtime traffic returned HTTP %d", response.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, 1024*1024))
	if err != nil {
		return privateProxyRuntimeTraffic{}, fmt.Errorf("read Tsubasa runtime traffic body: %w", err)
	}
	return parseTsubasaTraffic(body)
}

func parseTsubasaTraffic(body []byte) (privateProxyRuntimeTraffic, error) {
	var users []tsubasaControlUser
	if err := json.Unmarshal(body, &users); err != nil {
		return privateProxyRuntimeTraffic{}, fmt.Errorf("decode Tsubasa runtime traffic: %w", err)
	}
	var traffic privateProxyRuntimeTraffic
	for _, user := range users {
		traffic.InFlow += maxInt64(user.BytesFromClient)
		traffic.OutFlow += maxInt64(user.BytesToClient)
	}
	return traffic, nil
}

func (m *privateProxyRuntimeManager) ensureTsubasaBinary() error {
	m.tsubasaBinaryMu.Lock()
	defer m.tsubasaBinaryMu.Unlock()
	binaryPath := m.tsubasaBinaryPath()
	if m.tsubasaBinaryUsable {
		return nil
	}
	asset, expectedHash, err := tsubasaAssetFor("tsubasa", runtime.GOOS, runtime.GOARCH, tsubasaArchiveSHA256)
	if err != nil {
		if info, statErr := os.Stat(binaryPath); statErr == nil && info.Mode().IsRegular() && exec.Command(binaryPath, "-version").Run() == nil {
			m.tsubasaBinaryUsable = true
			return nil
		}
		return err
	}
	url := "https://github.com/AFK-in-RL/tsubasa/releases/download/v" + tsubasaRuntimeVersion + "/" + asset
	if err := m.ensureVerifiedTarGzBinary(binaryPath, "tsubasa-tun", url, asset, expectedHash); err != nil {
		return err
	}
	m.tsubasaBinaryUsable = true
	return nil
}

func (m *privateProxyRuntimeManager) ensureYamabikoBinary() error {
	m.yamabikoBinaryMu.Lock()
	defer m.yamabikoBinaryMu.Unlock()
	binaryPath := m.yamabikoBinaryPath()
	if m.yamabikoBinaryUsable {
		return nil
	}
	asset, expectedHash, err := tsubasaAssetFor("yamabiko", runtime.GOOS, runtime.GOARCH, yamabikoArchiveSHA256)
	if err != nil {
		if info, statErr := os.Stat(binaryPath); statErr == nil && info.Mode().IsRegular() && exec.Command(binaryPath, "-version").Run() == nil {
			m.yamabikoBinaryUsable = true
			return nil
		}
		return err
	}
	url := "https://github.com/AFK-in-RL/yamabiko/releases/download/v" + tsubasaRuntimeVersion + "/" + asset
	if err := m.ensureVerifiedTarGzBinary(binaryPath, "yamabiko", url, asset, expectedHash); err != nil {
		return err
	}
	m.yamabikoBinaryUsable = true
	return nil
}

func tsubasaAssetFor(prefix, goos, goarch string, checksums map[string]string) (string, string, error) {
	if goos != "linux" {
		return "", "", fmt.Errorf("%s runtime is supported only on Linux nodes", prefix)
	}
	asset := fmt.Sprintf("%s-%s-linux-%s.tar.gz", prefix, tsubasaRuntimeVersion, goarch)
	sum, ok := checksums[asset]
	if !ok {
		return "", "", fmt.Errorf("%s runtime is not supported on linux/%s", prefix, goarch)
	}
	return asset, sum, nil
}

func (m *privateProxyRuntimeManager) ensureVerifiedTarGzBinary(binaryPath, executableName, downloadURL, assetName, expectedSHA256 string) error {
	if info, err := os.Stat(binaryPath); err == nil && info.Mode().IsRegular() {
		if exec.Command(binaryPath, "-version").Run() == nil {
			return nil
		}
		_ = os.Remove(binaryPath)
	}
	if err := os.MkdirAll(m.directory, 0700); err != nil {
		return err
	}
	archivePath := filepath.Join(m.directory, "."+assetName+".tmp")
	client := &http.Client{Timeout: 2 * time.Minute}
	if err := downloadFile(client, downloadURL, archivePath, 64*1024*1024); err != nil {
		_ = os.Remove(archivePath)
		return fmt.Errorf("download %s runtime: %w", executableName, err)
	}
	defer os.Remove(archivePath)
	if err := verifyArchiveExtractBinary(archivePath, binaryPath, executableName, expectedSHA256); err != nil {
		return err
	}
	if output, err := exec.Command(binaryPath, "-version").CombinedOutput(); err != nil {
		_ = os.Remove(binaryPath)
		return fmt.Errorf("%s runtime cannot start on this system: %v %s", executableName, err, strings.TrimSpace(string(output)))
	}
	return nil
}

func verifyArchiveExtractBinary(archivePath, binaryPath, executableName, expectedSHA256 string) error {
	actualSHA256, err := xrayFileSHA256(archivePath)
	if err != nil {
		return fmt.Errorf("hash %s archive: %w", executableName, err)
	}
	if !strings.EqualFold(actualSHA256, expectedSHA256) {
		return fmt.Errorf("%s archive SHA-256 mismatch: got %s, want %s", executableName, actualSHA256, expectedSHA256)
	}
	temporary := binaryPath + ".tmp"
	if err := extractTarGzExecutable(archivePath, temporary, executableName); err != nil {
		_ = os.Remove(temporary)
		return err
	}
	if err := os.Chmod(temporary, 0755); err != nil {
		_ = os.Remove(temporary)
		return err
	}
	return os.Rename(temporary, binaryPath)
}

func extractTarGzExecutable(archivePath, target, executableName string) error {
	file, err := os.Open(archivePath)
	if err != nil {
		return err
	}
	defer file.Close()
	gzipReader, err := gzip.NewReader(file)
	if err != nil {
		return err
	}
	defer gzipReader.Close()
	archive := tar.NewReader(gzipReader)
	for {
		header, err := archive.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return err
		}
		if filepath.Base(header.Name) != executableName || !header.FileInfo().Mode().IsRegular() {
			continue
		}
		output, err := os.OpenFile(target, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0700)
		if err != nil {
			return err
		}
		written, copyErr := io.Copy(output, io.LimitReader(archive, 128*1024*1024))
		closeErr := output.Close()
		if copyErr != nil {
			return copyErr
		}
		if closeErr != nil {
			return closeErr
		}
		if written == 0 {
			return fmt.Errorf("%s executable is empty", executableName)
		}
		return nil
	}
	return fmt.Errorf("%s executable is missing from archive", executableName)
}
