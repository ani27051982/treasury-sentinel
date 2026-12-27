// Author: Animesh Kumar Dubey
const number = (digits: number, options: Intl.NumberFormatOptions = {}) =>
  new Intl.NumberFormat("en-GB", { maximumFractionDigits: digits, ...options });

export const money = (amount: number, currency = "EUR") =>
  number(0, { style: "currency", currency, minimumFractionDigits: 0 }).format(amount);
/** With its cents, for the payment that two people decide about: 482,500 stays short and 120.35 stays whole. */
export const exact = (amount: number, currency: string) => {
  const text = new Intl.NumberFormat("en-GB", { style: "currency", currency }).format(amount);
  return Number.isInteger(amount) ? text.replace(/\.0+$/, "") : text;
};
export const short = (eur: number) =>
  number(1, { style: "currency", currency: "EUR", notation: "compact", minimumFractionDigits: 0 }).format(eur);
export const count = (value: number) => number(0).format(value);
export const percent = (share: number, digits = 0) => number(digits, { style: "percent" }).format(share);

export const time = (at: string) =>
  new Date(at).toLocaleString("en-GB", { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
export const day = (at: string) =>
  new Date(`${at}T00:00:00Z`).toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short", timeZone: "UTC" });

/** How long somebody still has, or since when it is too late. */
export function left(until: string, now = Date.now()): string {
  const minutes = Math.round((Date.parse(until) - now) / 60_000);
  if (minutes <= 0) return "Time is over";
  return minutes < 60 ? `${minutes} min left` : `${Math.floor(minutes / 60)} h ${minutes % 60} min left`;
}

const RAILS: Record<string, string> = { SEPA_INSTANT: "SEPA instant", SWIFT: "SWIFT", INTERNAL_LEDGER: "Internal ledger" };
export const rail = (name: string) => RAILS[name] ?? name;

/** "WAITING_LONG" and "decision.proposed" as words. */
export const words = (code: string) => {
  const text = code.replace(/[._-]/g, " ").toLowerCase();
  return text.charAt(0).toUpperCase() + text.slice(1);
};
