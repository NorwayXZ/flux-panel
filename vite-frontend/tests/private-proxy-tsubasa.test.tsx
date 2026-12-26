import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import ProxyImport from "@/components/proxy-import";
import ProxySubscriptionModal from "@/components/proxy-subscription-modal";

vi.mock("@/api", () => ({
  getPrivateProxySubscription: vi.fn(async () => ({
    code: 0,
    data: { token: "a".repeat(48) },
  })),
}));

describe("Tsubasa private proxy client import and subscription", () => {
  it("shows Yamabiko subscription and yamabiko.toml config for Tsubasa without Clash or sing-box rows", async () => {
    render(
      <ProxyImport
        config={{
          proxyType: "tsubasa",
          name: "香港Tsubasa",
          host: "203.0.113.10",
          port: 443,
          uri: "tsubasa://secret-123456@203.0.113.10:443?ip=10.67.2.0%2F24&look=quic&sni=www.cloudflare.com#%E9%A6%99%E6%B8%AFTsubasa",
          yamabiko:
            'nodes = ["tsubasa://secret-123456@203.0.113.10:443?ip=10.67.2.0%2F24&look=quic&sni=www.cloudflare.com#%E9%A6%99%E6%B8%AFTsubasa"]\nactive = "香港Tsubasa"\ntun-addr = "10.67.2.2/24"\n',
        }}
        proxyId={88}
      />,
    );

    expect(await screen.findByText("Yamabiko")).toBeTruthy();
    expect(screen.getByText("下载 Yamabiko")).toBeTruthy();
    expect(screen.queryByText("sing-box")).toBeNull();
    expect(screen.queryByText("Clash / mihomo")).toBeNull();

    fireEvent.click(
      screen.getByRole("button", {
        name: /查看 yamabiko\.toml 配置内容/,
      }),
    );
    expect(screen.getByDisplayValue(/tun-addr = "10\.67\.2\.2\/24"/)).toBeTruthy();
  });

  it("includes Yamabiko subscription URL in the subscription modal", async () => {
    render(<ProxySubscriptionModal isOpen onClose={() => undefined} />);

    expect(await screen.findByText("Yamabiko (Tsubasa)")).toBeTruthy();
    expect(screen.getByText(/&format=yamabiko$/)).toBeTruthy();
  });
});
