// Shared with Android and Python via tests/fixtures/android/exercise_urls.json.
// Only canonical IPv4 or ASCII DNS labels are portable across the three parsers.
function supportedHost(host: string) {
  const labels = host.toLowerCase().split(".");
  const suffix = labels[labels.length - 1];
  if (/^\d+$/.test(suffix)) {
    return labels.length === 4 && labels.every(part =>
      /^\d+$/.test(part) && Number(part) <= 255 && String(Number(part)) === part);
  }
  return /^[a-z]/.test(suffix) && labels.every(label =>
    label.length > 0 && label.length <= 63 && !label.startsWith("-")
    && !label.endsWith("-") && !label.startsWith("xn--"));
}

export function videoHost(value: string) {
  try {
    const match = /^https:\/\/([a-z\d.-]+)(:\d{1,5})?([/?#]|$)/i.exec(value);
    if (!match || !supportedHost(match[1])) return;
    const url = new URL(value);
    const path = value.slice(8).split(/[?#]/, 1)[0];
    if (url.hostname !== match[1].toLowerCase() || url.port === "0"
      || path.includes("[") || path.includes("]") || url.hash.slice(1).includes("#")
      || [...value].length > 2048
      || /[\p{C}\p{Z}\\<>"{}|^\x60]|%(?![\da-fA-F]{2})/u.test(value)) return;
    return url.hostname;
  } catch {
    return;
  }
}
