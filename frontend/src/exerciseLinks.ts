export function videoHost(value: string) {
  try {
    const url = new URL(value);
    const rawHost = value.slice(8).split(/[/:?#]/, 1)[0];
    if (url.hostname.toLowerCase() !== rawHost.toLowerCase() || /[\[\]]/.test(url.pathname)
      || url.hash.slice(1).includes("#") || [...value].length > 2048 || !/^https:\/\/[a-z\d.-]+(:\d+)?([/?#]|$)/i.test(value)
      || /[\s\\<>"{}|^\x60]|%(?![\da-fA-F]{2})/.test(value) || url.port === "0"
      || url.hostname.split(".").some(label => !label || label.length > 63 || label.startsWith("-") || label.endsWith("-"))) return;
    return url.hostname;
  } catch {
    return;
  }
}
