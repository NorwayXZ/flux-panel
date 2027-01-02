/**
 * 数据导出功能（轻量版：支持带 UTF-8 BOM 的 CSV 与 JSON，无需重型 Excel 依赖库，CSV 可由 Excel 直接打开）
 */

import { Button } from "@heroui/button";
import {
  Dropdown,
  DropdownTrigger,
  DropdownMenu,
  DropdownItem,
} from "@heroui/dropdown";
import { Download, FileJson, FileText } from "lucide-react";
import { useState } from "react";
import toast from "react-hot-toast";

export type ExportFormat = "csv" | "json";

export interface ExportColumn<T = any> {
  key: keyof T | string;
  label: string;
  format?: (value: any, item: T) => string | number;
}

export interface ExportOptions<T = any> {
  data: T[];
  filename: string;
  format: ExportFormat;
  columns?: ExportColumn<T>[];
  includeTimestamp?: boolean;
}

export function exportToCSV<T>(options: ExportOptions<T>): void {
  const { data, filename, columns, includeTimestamp = true } = options;

  if (data.length === 0) {
    throw new Error("没有数据可导出");
  }

  const cols: ExportColumn<T>[] =
    columns ||
    Object.keys(data[0] as object).map((key) => ({
      key,
      label: key,
    }));

  const headers = cols.map((col) => escapeCsvCell(col.label)).join(",");
  const rows = data.map((item) =>
    cols
      .map((col) => {
        const value = col.format
          ? col.format((item as any)[col.key], item)
          : (item as any)[col.key];

        return escapeCsvCell(value);
      })
      .join(","),
  );

  const csv = [headers, ...rows].join("\n");
  const BOM = "\uFEFF";
  const blob = new Blob([BOM + csv], { type: "text/csv;charset=utf-8;" });
  const finalFilename = includeTimestamp
    ? `${filename}_${getTimestamp()}.csv`
    : `${filename}.csv`;

  downloadBlob(blob, finalFilename);
}

export function exportToJSON<T>(options: ExportOptions<T>): void {
  const { data, filename, columns, includeTimestamp = true } = options;

  if (data.length === 0) {
    throw new Error("没有数据可导出");
  }

  const exportData = columns
    ? data.map((item) => {
        const obj: Record<string, unknown> = {};

        columns.forEach((col) => {
          obj[col.label] = col.format
            ? col.format((item as any)[col.key], item)
            : (item as any)[col.key];
        });

        return obj;
      })
    : data;

  const json = JSON.stringify(exportData, null, 2);
  const blob = new Blob([json], { type: "application/json;charset=utf-8;" });
  const finalFilename = includeTimestamp
    ? `${filename}_${getTimestamp()}.json`
    : `${filename}.json`;

  downloadBlob(blob, finalFilename);
}

export async function exportData<T>(options: ExportOptions<T>): Promise<void> {
  switch (options.format) {
    case "csv":
      exportToCSV(options);
      break;
    case "json":
      exportToJSON(options);
      break;
    default:
      throw new Error(`不支持的导出格式: ${options.format}`);
  }
}

export function escapeCsvCell(value: unknown): string {
  let text = String(value ?? "");

  if (typeof value === "string" && /^[\s]*[=+\-@]/.test(text)) {
    text = `'${text}`;
  }

  return /[,\r\n"]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

function downloadBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");

  link.href = url;
  link.download = filename;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
  URL.revokeObjectURL(url);
}

function getTimestamp(): string {
  const now = new Date();
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, "0");
  const day = String(now.getDate()).padStart(2, "0");
  const hour = String(now.getHours()).padStart(2, "0");
  const minute = String(now.getMinutes()).padStart(2, "0");
  const second = String(now.getSeconds()).padStart(2, "0");

  return `${year}${month}${day}_${hour}${minute}${second}`;
}

export interface ExportMenuProps<T = any> {
  data: T[];
  filename: string;
  columns?: ExportColumn<T>[];
  formats?: ExportFormat[];
  variant?: "solid" | "flat" | "bordered" | "light";
  color?: "default" | "primary" | "success" | "warning" | "danger";
  size?: "sm" | "md" | "lg";
  iconOnly?: boolean;
  className?: string;
  onBeforeExport?: (format: ExportFormat) => void;
  onAfterExport?: (format: ExportFormat) => void;
}

export function ExportMenu<T>({
  data,
  filename,
  columns,
  formats = ["csv", "json"],
  variant = "flat",
  color = "default",
  size = "md",
  iconOnly = false,
  className,
  onBeforeExport,
  onAfterExport,
}: ExportMenuProps<T>) {
  const [busy, setBusy] = useState(false);
  const handleExport = async (format: ExportFormat) => {
    if (busy) return;
    setBusy(true);
    try {
      onBeforeExport?.(format);
      await exportData({ data, filename, format, columns });
      onAfterExport?.(format);
    } catch (error) {
      toast.error(error instanceof Error ? error.message : "导出失败");
    } finally {
      setBusy(false);
    }
  };

  const formatConfig = {
    csv: {
      label: "导出为 CSV（Excel 可直接打开）",
      icon: <FileText className="h-4 w-4" />,
    },
    json: {
      label: "导出为 JSON",
      icon: <FileJson className="h-4 w-4" />,
    },
  };

  return (
    <Dropdown>
      <DropdownTrigger>
        <Button
          aria-label="导出数据"
          className={className}
          color={color}
          isDisabled={busy || data.length === 0}
          isIconOnly={iconOnly}
          isLoading={busy}
          size={size}
          startContent={
            !iconOnly ? <Download className="h-4 w-4" /> : undefined
          }
          variant={variant}
        >
          {iconOnly ? <Download className="h-4 w-4" /> : "导出"}
        </Button>
      </DropdownTrigger>
      <DropdownMenu aria-label="导出格式">
        {formats.map((format) => (
          <DropdownItem
            key={format}
            startContent={formatConfig[format].icon}
            textValue={formatConfig[format].label}
            onPress={() => void handleExport(format)}
          >
            {formatConfig[format].label}
          </DropdownItem>
        ))}
      </DropdownMenu>
    </Dropdown>
  );
}

export interface QuickExportButtonProps<T = any> {
  data: T[];
  filename: string;
  format: ExportFormat;
  columns?: ExportColumn<T>[];
  variant?: "solid" | "flat" | "bordered" | "light";
  color?: "default" | "primary" | "success" | "warning" | "danger";
  size?: "sm" | "md" | "lg";
  className?: string;
  children?: React.ReactNode;
}

export function QuickExportButton<T>({
  data,
  filename,
  format,
  columns,
  variant = "flat",
  color = "default",
  size = "md",
  className,
  children,
}: QuickExportButtonProps<T>) {
  const [busy, setBusy] = useState(false);
  const handleExport = async () => {
    if (busy) return;
    setBusy(true);
    try {
      await exportData({ data, filename, format, columns });
    } catch (error) {
      toast.error(error instanceof Error ? error.message : "导出失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <Button
      className={className}
      color={color}
      isDisabled={busy || data.length === 0}
      isLoading={busy}
      size={size}
      startContent={<Download className="h-4 w-4" />}
      variant={variant}
      onPress={() => void handleExport()}
    >
      {children || `导出为 ${format.toUpperCase()}`}
    </Button>
  );
}
