import assert from "node:assert/strict";
import {
  RELAY_MAX_RAW_BYTES,
  shouldUseLocalNetworkShare,
  formatLocalShareCode,
  buildLocalServerItems,
} from "../src/sharing/localSharePlan";
import type { Note, VaultFile } from "../src/types";

console.log("running local share tests...");

// 1. Threshold check: >3.0 MB raw (which exceeds ~4 MB relay limit after base64) uses local share
assert.equal(shouldUseLocalNetworkShare(2 * 1024 * 1024), false);
assert.equal(shouldUseLocalNetworkShare(RELAY_MAX_RAW_BYTES), false);
assert.equal(shouldUseLocalNetworkShare(4.1 * 1024 * 1024), true);
assert.equal(shouldUseLocalNetworkShare(50 * 1024 * 1024), true);
console.log("ok - files > 4 MB route to local network share");

// 2. Code formatting
assert.equal(formatLocalShareCode("123456"), "123 456");
assert.equal(formatLocalShareCode("123 456"), "123 456");
console.log("ok - 6-digit code formats cleanly");

// 3. Payload builder handles large files + notes + fallback MIME
const largePdf: VaultFile = {
  id: "f-big",
  folderId: "root",
  name: "Passport Scan.pdf",
  mime: "application/octet-stream",
  size: 12 * 1024 * 1024,
  storedAs: "f-big.pdf",
  addedAt: 1000,
};

const sampleNote: Note = {
  id: "n-1",
  title: "WiFi Info",
  content: "Guest network details",
  createdAt: 1000,
  updatedAt: 2000,
};

const items = buildLocalServerItems([
  { kind: "file", file: largePdf, path: "file:///data/user/0/com.docvault.app/files/vault/files/f-big.pdf" },
  { kind: "note", note: sampleNote },
]);

assert.equal(items.length, 2);
assert.equal(items[0].kind, "file");
if (items[0].kind === "file") {
  assert.equal(items[0].mime, "application/pdf");
  assert.equal(items[0].size, 12 * 1024 * 1024);
  assert.ok(items[0].path.endsWith("f-big.pdf"));
}
assert.equal(items[1].kind, "note");
if (items[1].kind === "note") {
  assert.equal(items[1].mime, "text/plain");
  assert.ok(items[1].textContent.includes("WiFi Info"));
  assert.ok(items[1].textContent.includes("Guest network details"));
  assert.ok(items[1].size > 0);
}
console.log("ok - local server payload builder normalizes large files and notes");

console.log("All local share tests passed!");
