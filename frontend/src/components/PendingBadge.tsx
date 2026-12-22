/** Small pill marking a bank transaction that has not posted yet. */
export function PendingBadge() {
  return (
    <span
      className="inline-flex items-center rounded-full bg-[#FEF3C7] px-2 py-0.5 text-[11px] font-medium text-[#92400E]"
      title="Pending at the bank: counted in Checking Balance so it tracks your Available balance, and updated automatically when it posts"
    >
      Pending
    </span>
  );
}
