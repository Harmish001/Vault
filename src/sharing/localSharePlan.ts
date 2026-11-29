import type { Note, VaultFile } from "../types";
import { guessMime } from "../utils";

/**
 * Web relay accepts up to 4.5 MB HTTP bodies; base64 + JSON + AES-GCM adds ~35% overhead.
 * Anything above 3.0 MB raw switches to local same-network sharing so large files transfer
 * directly over Wi-Fi without size limits.
 */
export const RELAY_MAX_RAW_BYTES = 3.0 * 1024 * 1024;

export type LocalShareSource =
  | { kind: "file"; file: VaultFile; path: string }
  | { kind: "note"; note: Note };

export type LocalServerItemInput =
  | { kind: "file"; id: string; name: string; mime: string; size: number; path: string }
  | { kind: "note"; id: string; name: string; mime: "text/plain"; size: number; textContent: string };

export function shouldUseLocalNetworkShare(totalRawBytes: number): boolean {
  return totalRawBytes > RELAY_MAX_RAW_BYTES;
}

export function formatLocalShareCode(code: string): string {
  const clean = code.replace(/\s+/g, "");
  if (clean.length <= 3) return clean;
  return `${clean.slice(0, 3)} ${clean.slice(3)}`;
}

export function buildLocalServerItems(sources: LocalShareSource[]): LocalServerItemInput[] {
  return sources.map((src) => {
    if (src.kind === "file") {
      const { file, path } = src;
      return {
        kind: "file",
        id: file.id,
        name: file.name,
        mime: guessMime(file.name, file.mime),
        size: file.size || 0,
        path,
      };
    }

    const { note } = src;
    const title = note.title?.trim() || "Untitled Note";
    const textContent = note.content ? `${title}\n\n${note.content}` : title;
    const size = new TextEncoder().encode(textContent).length;
    return {
      kind: "note",
      id: note.id,
      name: title,
      mime: "text/plain",
      size,
      textContent,
    };
  });
}
