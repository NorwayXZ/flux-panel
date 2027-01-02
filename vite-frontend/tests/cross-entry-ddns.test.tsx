import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";

import DynamicDnsPage from "@/pages/dynamic-dns";

vi.mock("@/api", () => ({
  getDynamicDnsOverview: vi.fn(async () => ({
    code: 0,
    data: {
      rules: [
        {
          id: 1,
          name: "阿里云香港1",
          sourceType: "node",
          nodeId: 10,
          nodeName: "香港轻量-1",
          nodeVersion: "2.85.0",
          nodeOnline: true,
          providerSource: "dns",
          providerRefId: 3,
          provider: "cloudflare",
          providerAccountName: "CF 主账号",
          zoneRefId: 8,
          zoneName: "example.com",
          recordName: "ali1.example.com",
          recordType: "A",
          ttl: 60,
          checkIntervalSeconds: 30,
          enabled: true,
          syncNodeIp: true,
          lastDetectedIp: "47.242.88.99",
          lastAppliedIp: "47.242.88.99",
          lastStatus: "success",
        },
      ],
      providers: [
        {
          source: "dns",
          id: 3,
          name: "CF 主账号",
          provider: "cloudflare",
          enabled: true,
          zoneRefId: 8,
          zoneName: "example.com",
          optionKey: "dns:3:8",
        },
      ],
      summary: { rules: 1, active: 1, healthy: 1, errors: 0 },
      minimumAgentVersion: "2.21.0",
    },
  })),
  getNodeList: vi.fn(async () => ({
    code: 0,
    data: [{ id: 10, name: "香港轻量-1", status: 1, version: "2.85.0" }],
  })),
  getInternalConnectors: vi.fn(async () => ({ code: 0, data: [] })),
  getDynamicDnsHistory: vi.fn(async () => ({ code: 0, data: [] })),
  saveDynamicDnsRule: vi.fn(async () => ({ code: 0 })),
  saveDynamicDnsProvider: vi.fn(async () => ({ code: 0 })),
  deleteDynamicDnsRule: vi.fn(async () => ({ code: 0 })),
  deleteDynamicDnsProvider: vi.fn(async () => ({ code: 0 })),
  runDynamicDnsRule: vi.fn(async () => ({ code: 0 })),
}));

describe("Dynamic DNS node & entry failover auto-sync UI", () => {
  it("shows failover sync badge on node DDNS cards and defaults new node rules to fast sync", async () => {
    render(
      <MemoryRouter>
        <DynamicDnsPage />
      </MemoryRouter>,
    );

    expect(await screen.findByText("联动节点与容灾")).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "新建规则" }));
    expect(
      await screen.findByText("自动同步节点公网地址与入口容灾"),
    ).toBeTruthy();
    expect(screen.getByDisplayValue("60")).toBeTruthy();
    expect(screen.getByDisplayValue("30")).toBeTruthy();
  });
});
