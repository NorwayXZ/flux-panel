import {
  render,
  screen,
  fireEvent,
  cleanup,
} from "@testing-library/react";
import { MemoryRouter, Routes, Route, useLocation } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  NetworkDetectionWorkspace,
  ForwardWorkspace,
  LegacyModuleRedirect,
} from "../src/components/module-workspace";

vi.mock("@/pages/network-tools", () => ({ default: () => <p>诊断内容</p> }));
vi.mock("@/pages/forward", () => ({ default: () => <p>转发列表内容</p> }));
vi.mock("@/pages/multi-line-aggregation", () => ({
  default: () => <p>动态线路内容</p>,
}));
vi.mock("@/utils/auth", () => ({ isAdmin: () => true }));

afterEach(cleanup);

function Location() {
  const l = useLocation();
  return <p>{l.pathname + l.search + l.hash}</p>;
}

describe("精简后的功能入口", () => {
  it("保留旧地址参数并跳转到网络诊断", async () => {
    render(
      <MemoryRouter initialEntries={["/old?node=7&h5=true#result"]}>
        <Routes>
          <Route
            path="/old"
            element={
              <LegacyModuleRedirect to="/network-detection/diagnostics" />
            }
          />
          <Route path="*" element={<Location />} />
        </Routes>
      </MemoryRouter>,
    );
    expect(
      await screen.findByText(
        "/network-detection/diagnostics?node=7&h5=true#result",
      ),
    ).toBeTruthy();
  });

  it("网络检测直接渲染轻量诊断工具并将已移除子路径回退到诊断页", async () => {
    render(
      <MemoryRouter initialEntries={["/network-detection/bandwidth"]}>
        <Routes>
          <Route
            path="/network-detection/*"
            element={<NetworkDetectionWorkspace />}
          />
        </Routes>
      </MemoryRouter>,
    );
    expect(await screen.findByText("诊断内容")).toBeTruthy();
  });

  it("转发列表和动态线路策略在同一入口且可切回", async () => {
    render(
      <MemoryRouter initialEntries={["/forward?tab=line-strategy"]}>
        <ForwardWorkspace />
      </MemoryRouter>,
    );
    expect(await screen.findByText("动态线路内容")).toBeTruthy();
    fireEvent.click(screen.getByRole("tab", { name: "转发列表与策略配置" }));
    expect(await screen.findByText("转发列表内容")).toBeTruthy();
  });
});
