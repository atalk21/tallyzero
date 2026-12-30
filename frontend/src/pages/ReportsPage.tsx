import { Fragment, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Bar,
  BarChart,
  CartesianGrid,
  Legend,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { ChevronLeft, ChevronRight } from "lucide-react";
import { useTheme } from "../context/ThemeContext";
import { ExportCard } from "../components/ExportCard";
import { api } from "../lib/api";
import {
  formatBpsPercent,
  formatCents,
  formatMonthLabel,
  MONTH_NAMES,
  shiftMonth,
} from "../lib/money";
import {
  buildSpendingView,
  type SpendingReportMode,
} from "../lib/spendingReportView";

/** Recharts draws with inline SVG colors, so chart palettes are chosen per theme. */
const CHART_COLORS = {
  light: {
    grid: "#E7E5E4",
    axis: "#64748B",
    axisStrong: "#1E293B",
    axisLine: "#E7E5E4",
    planned: "#CBD5E1",
    income: "#0F766E",
    spent: "#C2410C",
    tooltipBg: "#FFFFFF",
    tooltipBorder: "#E7E5E4",
    tooltipText: "#1E293B",
    cursor: "rgba(30, 41, 59, 0.06)",
  },
  dark: {
    grid: "#2A3542",
    axis: "#9AA8BA",
    axisStrong: "#F1F5F9",
    axisLine: "#2A3542",
    planned: "#64748B",
    income: "#2DD4BF",
    spent: "#FB923C",
    tooltipBg: "#1E2732",
    tooltipBorder: "#3B4858",
    tooltipText: "#F1F5F9",
    cursor: "rgba(241, 245, 249, 0.06)",
  },
} as const;

export function ReportsPage() {
  const now = new Date();
  const [year, setYear] = useState(now.getFullYear());
  const [month, setMonth] = useState(now.getMonth() + 1);
  const [trendMonths, setTrendMonths] = useState<3 | 6 | 12>(6);
  const [spendingMode, setSpendingMode] = useState<SpendingReportMode>("actual");
  const { resolvedTheme } = useTheme();
  const chart = CHART_COLORS[resolvedTheme];

  const spendingQuery = useQuery({
    queryKey: ["reports", "spending", year, month],
    queryFn: () => api.spendingReport(year, month),
  });

  const trendQuery = useQuery({
    queryKey: ["reports", "trend", trendMonths, year, month],
    queryFn: () => api.monthlyTrend(trendMonths, year, month),
  });

  const spending = spendingQuery.data;
  const currency = spending?.currency_code ?? "USD";

  const spendingView = buildSpendingView(spending?.groups ?? [], spendingMode);
  const plannedMode = spendingMode === "planned";

  // Actual mode keeps the existing grouped Planned-vs-Actual chart, in server order.
  const spendingChartData = plannedMode
    ? spendingView.groups.map((g) => ({
        name: g.name,
        Planned: g.planned_cents / 100,
        plannedCents: g.planned_cents,
      }))
    : (spending?.groups ?? []).map((g) => ({
        name: g.name,
        Planned: g.planned_cents / 100,
        Actual: g.actual_cents / 100,
        plannedCents: g.planned_cents,
        actualCents: g.actual_cents,
      }));

  const trendChartData = (trendQuery.data?.months ?? []).map((m) => ({
    label: `${MONTH_NAMES[m.month - 1]?.slice(0, 3)} ${String(m.year).slice(-2)}`,
    Income: m.actual_income_cents / 100,
    Planned: m.planned_outflow_cents / 100,
    Spent: m.actual_spent_cents / 100,
    raw: m,
  }));

  return (
    <div className="space-y-6">
      {/* Header & Month Picker */}
      <div className="flex flex-wrap items-center justify-between gap-4">
        <div>
          <h1 className="font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">
            Reports &amp; Trends
          </h1>
          <p className="text-sm text-[#64748B]">
            Category spending breakdown and month-over-month cash flow.
          </p>
        </div>

        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => {
              const p = shiftMonth(year, month, -1);
              setYear(p.year);
              setMonth(p.month);
            }}
            className="rounded-lg border border-[#E7E5E4] bg-white p-2 hover:bg-[#FAF9F6]"
            aria-label="Previous month"
          >
            <ChevronLeft className="h-4 w-4" />
          </button>
          <span className="min-w-[160px] text-center font-serif text-lg font-semibold text-[#1E293B]">
            {formatMonthLabel(year, month)}
          </span>
          <button
            type="button"
            onClick={() => {
              const n = shiftMonth(year, month, 1);
              setYear(n.year);
              setMonth(n.month);
            }}
            className="rounded-lg border border-[#E7E5E4] bg-white p-2 hover:bg-[#FAF9F6]"
            aria-label="Next month"
          >
            <ChevronRight className="h-4 w-4" />
          </button>
        </div>
      </div>

      {/* Summary KPI Cards */}
      {spending && (
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
          <div className="rounded-2xl border border-[#E7E5E4] bg-white p-5 shadow-sm">
            <p className="text-xs font-medium uppercase tracking-wide text-[#64748B]">
              Actual Income
            </p>
            <p className="figures mt-1 text-2xl font-bold text-[#0F766E]">
              {formatCents(spending.total_income_actual_cents, currency)}
            </p>
            <p className="figures mt-0.5 text-xs text-[#64748B]">
              Planned {formatCents(spending.total_income_planned_cents, currency)}
            </p>
          </div>

          <div className="rounded-2xl border border-[#E7E5E4] bg-white p-5 shadow-sm">
            <p className="text-xs font-medium uppercase tracking-wide text-[#64748B]">
              Actual Spending &amp; Savings
            </p>
            <p className="figures mt-1 text-2xl font-bold text-[#1E293B]">
              {formatCents(spending.total_spent_actual_cents, currency)}
            </p>
            <p className="figures mt-0.5 text-xs text-[#64748B]">
              Planned {formatCents(spending.total_spent_planned_cents, currency)}
            </p>
          </div>

          <div className="rounded-2xl border border-[#E7E5E4] bg-white p-5 shadow-sm">
            <p className="text-xs font-medium uppercase tracking-wide text-[#64748B]">
              Net Cash Flow
            </p>
            <p
              className={`figures mt-1 text-2xl font-bold ${
                spending.net_actual_cents >= 0 ? "text-[#0F766E]" : "text-[#B91C1C]"
              }`}
            >
              {formatCents(spending.net_actual_cents, currency, { showPlus: true })}
            </p>
            <p className="mt-0.5 text-xs text-[#64748B]">Actual Income − Actual Outflows</p>
          </div>
        </div>
      )}

      {/* Spending by Category Chart */}
      <section className="rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="font-serif text-lg font-semibold text-[#1E293B]">
              Spending by Category Group — {formatMonthLabel(year, month)}
            </h2>
            {plannedMode && spending && spendingView.groups.length > 0 && (
              <p className="figures mt-0.5 text-xs text-[#64748B]">
                Planned total {formatCents(spendingView.total_cents, currency)}
              </p>
            )}
          </div>
          <div
            role="radiogroup"
            aria-label="Show planned or actual spending by category"
            className="inline-flex rounded-full border border-[#E7E5E4] bg-[#FAF9F6] p-0.5"
          >
            {(["actual", "planned"] as const).map((m) => {
              const active = spendingMode === m;
              return (
                <button
                  key={m}
                  type="button"
                  role="radio"
                  aria-checked={active}
                  onClick={() => setSpendingMode(m)}
                  className={`rounded-full px-3 py-1 text-xs font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-[#0F766E] sm:px-4 ${
                    active
                      ? "bg-white text-[#1E293B] shadow-sm ring-1 ring-[#E7E5E4]"
                      : "text-[#64748B] hover:text-[#1E293B]"
                  }`}
                >
                  {m === "actual" ? "Actual" : "Planned"}
                </button>
              );
            })}
          </div>
        </div>
        {spendingChartData.length === 0 ? (
          <p className="mt-4 text-sm text-[#64748B]">
            {plannedMode && spending
              ? "Nothing is planned for this month."
              : "No spending data recorded for this month."}
          </p>
        ) : (
          <div className="mt-4 h-72 w-full">
            <ResponsiveContainer width="100%" height="100%">
              <BarChart
                data={spendingChartData}
                layout="vertical"
                margin={{ top: 8, right: 24, left: 24, bottom: 8 }}
              >
                <CartesianGrid strokeDasharray="3 3" stroke={chart.grid} />
                <XAxis stroke={chart.axisLine}
                  type="number"
                  tickFormatter={(v: number) => `$${v.toLocaleString()}`}
                  tick={{ fontSize: 12, fill: chart.axis }}
                />
                <YAxis stroke={chart.axisLine}
                  type="category"
                  dataKey="name"
                  width={120}
                  tick={{ fontSize: 12, fill: chart.axisStrong }}
                />
                <Tooltip
                  cursor={{ fill: chart.cursor }}
                  contentStyle={{
                    backgroundColor: chart.tooltipBg,
                    border: `1px solid ${chart.tooltipBorder}`,
                    borderRadius: 8,
                    color: chart.tooltipText,
                  }}
                  labelStyle={{ color: chart.tooltipText }}
                  itemStyle={{ color: chart.tooltipText }}
                  formatter={(value) =>
                    formatCents(Math.round(Number(value ?? 0) * 100), currency)
                  }
                />
                <Legend wrapperStyle={{ color: chart.axisStrong }} />
                <Bar dataKey="Planned" fill={plannedMode ? chart.income : chart.planned} radius={[0, 4, 4, 0]} />
                {!plannedMode && (
                  <Bar dataKey="Actual" fill={chart.income} radius={[0, 4, 4, 0]} />
                )}
              </BarChart>
            </ResponsiveContainer>
          </div>
        )}

        {/* Detailed Breakdown Table */}
        {plannedMode
          ? spending &&
            spending.groups.length > 0 &&
            spendingView.groups.length > 0 && (
              <div className="mt-6 overflow-x-auto rounded-xl border border-[#E7E5E4]">
                <table className="w-full border-collapse text-left text-sm">
                  <thead>
                    <tr className="border-b border-[#E7E5E4] bg-[#FAF9F6] text-xs font-semibold uppercase tracking-wide text-[#64748B]">
                      <th className="px-4 py-2.5">Category / Line Item</th>
                      <th className="px-4 py-2.5 text-right">Planned</th>
                      <th className="px-4 py-2.5 text-right">Share</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-[#E7E5E4]">
                    {spendingView.groups.map((g) => (
                      <Fragment key={g.group_id}>
                        <tr className="bg-[#FAF9F6]/70 font-semibold text-[#1E293B]">
                          <td className="px-4 py-2.5">
                            {g.name}{" "}
                            <span className="ml-1 text-xs font-normal capitalize text-[#64748B]">
                              ({g.kind})
                            </span>
                          </td>
                          <td className="figures px-4 py-2.5 text-right">
                            {formatCents(g.planned_cents, currency)}
                          </td>
                          <td className="figures px-4 py-2.5 text-right">
                            {formatBpsPercent(g.share_bps)}
                          </td>
                        </tr>
                        {g.line_items.map((li) => (
                          <tr key={li.line_item_id} className="text-xs text-[#64748B]">
                            <td className="py-2 pl-8 pr-4 text-[#1E293B]">{li.name}</td>
                            <td className="figures px-4 py-2 text-right">
                              {formatCents(li.planned_cents, currency)}
                            </td>
                            <td className="figures px-4 py-2 text-right">
                              {formatBpsPercent(li.share_bps)}
                            </td>
                          </tr>
                        ))}
                      </Fragment>
                    ))}
                    <tr className="bg-[#FAF9F6] font-semibold text-[#1E293B]">
                      <td className="px-4 py-2.5">Total planned</td>
                      <td className="figures px-4 py-2.5 text-right">
                        {formatCents(spendingView.total_cents, currency)}
                      </td>
                      <td className="figures px-4 py-2.5 text-right">
                        {formatBpsPercent(spendingView.groups.reduce((sum, g) => sum + g.share_bps, 0))}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            )
          : spending && spending.groups.length > 0 && (
          <div className="mt-6 overflow-x-auto rounded-xl border border-[#E7E5E4]">
            <table className="w-full border-collapse text-left text-sm">
              <thead>
                <tr className="border-b border-[#E7E5E4] bg-[#FAF9F6] text-xs font-semibold uppercase tracking-wide text-[#64748B]">
                  <th className="px-4 py-2.5">Category / Line Item</th>
                  <th className="px-4 py-2.5 text-right">Planned</th>
                  <th className="px-4 py-2.5 text-right">Actual</th>
                  <th className="px-4 py-2.5 text-right">Remaining</th>
                  <th className="px-4 py-2.5 text-right">Share</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#E7E5E4]">
                {spending.groups.map((g) => (
                  <>
                    <tr key={g.group_id} className="bg-[#FAF9F6]/70 font-semibold text-[#1E293B]">
                      <td className="px-4 py-2.5">
                        {g.name}{" "}
                        <span className="ml-1 text-xs font-normal capitalize text-[#64748B]">
                          ({g.kind})
                        </span>
                      </td>
                      <td className="figures px-4 py-2.5 text-right">
                        {formatCents(g.planned_cents, currency)}
                      </td>
                      <td className="figures px-4 py-2.5 text-right">
                        {formatCents(g.actual_cents, currency)}
                      </td>
                      <td className="figures px-4 py-2.5 text-right">
                        {formatCents(g.planned_cents - g.actual_cents, currency)}
                      </td>
                      <td className="figures px-4 py-2.5 text-right">
                        {formatBpsPercent(g.share_bps)}
                      </td>
                    </tr>
                    {g.line_items.map((li) => (
                      <tr key={li.line_item_id} className="text-xs text-[#64748B]">
                        <td className="py-2 pl-8 pr-4 text-[#1E293B]">{li.name}</td>
                        <td className="figures px-4 py-2 text-right">
                          {formatCents(li.planned_cents, currency)}
                        </td>
                        <td className="figures px-4 py-2 text-right">
                          {formatCents(li.actual_cents, currency)}
                        </td>
                        <td
                          className={`figures px-4 py-2 text-right ${
                            li.remaining_cents < 0 ? "font-semibold text-[#B91C1C]" : ""
                          }`}
                        >
                          {formatCents(li.remaining_cents, currency)}
                        </td>
                        <td className="figures px-4 py-2 text-right">
                          {formatBpsPercent(li.share_bps)}
                        </td>
                      </tr>
                    ))}
                  </>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>

      {/* Month-over-Month Trend */}
      <section className="rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="font-serif text-lg font-semibold text-[#1E293B]">
              Month-over-Month Trend
            </h2>
            <p className="text-xs text-[#64748B]">
              Actual income vs. planned outflows and actual spending ending {formatMonthLabel(year, month)}.
            </p>
          </div>
          <div className="flex rounded-lg border border-[#E7E5E4] bg-[#FAF9F6] p-1 text-xs font-medium">
            {([3, 6, 12] as const).map((n) => (
              <button
                key={n}
                type="button"
                onClick={() => setTrendMonths(n)}
                className={`rounded-md px-3 py-1 ${
                  trendMonths === n ? "bg-[#1E293B] text-white" : "text-[#64748B] hover:text-[#1E293B]"
                }`}
              >
                {n}M
              </button>
            ))}
          </div>
        </div>

        <div className="mt-4 h-72 w-full">
          <ResponsiveContainer width="100%" height="100%">
            <BarChart data={trendChartData} margin={{ top: 8, right: 16, left: 8, bottom: 8 }}>
              <CartesianGrid strokeDasharray="3 3" stroke={chart.grid} />
              <XAxis stroke={chart.axisLine} dataKey="label" tick={{ fontSize: 12, fill: chart.axis }} />
              <YAxis stroke={chart.axisLine}
                tickFormatter={(v: number) => `$${v.toLocaleString()}`}
                tick={{ fontSize: 12, fill: chart.axis }}
              />
              <Tooltip
                  cursor={{ fill: chart.cursor }}
                  contentStyle={{
                    backgroundColor: chart.tooltipBg,
                    border: `1px solid ${chart.tooltipBorder}`,
                    borderRadius: 8,
                    color: chart.tooltipText,
                  }}
                  labelStyle={{ color: chart.tooltipText }}
                  itemStyle={{ color: chart.tooltipText }}
                formatter={(value) => formatCents(Math.round(Number(value ?? 0) * 100), currency)}
              />
              <Legend wrapperStyle={{ color: chart.axisStrong }} />
              <Bar dataKey="Income" fill={chart.income} radius={[4, 4, 0, 0]} />
              <Bar dataKey="Planned" fill={chart.planned} radius={[4, 4, 0, 0]} />
              <Bar dataKey="Spent" fill={chart.spent} radius={[4, 4, 0, 0]} />
            </BarChart>
          </ResponsiveContainer>
        </div>
      </section>

      {/* Export & AI Context */}
      <ExportCard year={year} month={month} />
    </div>
  );
}
