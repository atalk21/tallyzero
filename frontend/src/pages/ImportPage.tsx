import { useState } from "react";
import { FileSpreadsheet, Landmark } from "lucide-react";
import { ImportCsvPage } from "./ImportCsvPage";
import { SimpleFinPanel } from "./SimpleFinPanel";

export function ImportPage() {
  const [tab, setTab] = useState<"simplefin" | "csv">("simplefin");
  const tabCls = (active: boolean) =>
    `inline-flex items-center gap-2 border-b-2 px-4 py-2 text-sm font-medium ${
      active ? "border-[#1E293B] text-[#1E293B]" : "border-transparent text-[#64748B] hover:text-[#1E293B]"
    }`;
  return (
    <div className="space-y-6">
      <div role="tablist" className="flex gap-1 border-b border-[#E7E5E4]">
        <button type="button" role="tab" aria-selected={tab === "simplefin"} onClick={() => setTab("simplefin")} className={tabCls(tab === "simplefin")}>
          <Landmark className="h-4 w-4" />
          SimpleFIN Bank Sync
        </button>
        <button type="button" role="tab" aria-selected={tab === "csv"} onClick={() => setTab("csv")} className={tabCls(tab === "csv")}>
          <FileSpreadsheet className="h-4 w-4" />
          CSV File Import
        </button>
      </div>
      {tab === "simplefin" ? <SimpleFinPanel /> : <ImportCsvPage />}
    </div>
  );
}
