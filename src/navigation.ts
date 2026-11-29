import type { BillParseResult } from "./capture/parseBill";
import type { CaptureSource } from "./types";

export type CaptureDraft = {
  result?: BillParseResult;
  source: CaptureSource;
  sourceText?: string;
  imageUris?: string[];
  originalName?: string;
  originalSize?: number;
};

import type { TabKey } from "./components/BottomNavBar";

export type RootStackParamList = {
  Home: { tab?: TabKey } | undefined;
  Folder: { id: string };
  Settings: undefined;
  /** pick: opened from the "Add document" launcher shortcut, so choose files first */
  Save: { pick?: boolean } | undefined;
  Scan: { folderId?: string } | undefined;
  FileDetails: { fileId: string };
  FileViewer: { fileId: string };
  Reminders: undefined;
  ReminderEdit: { id?: string; draft?: CaptureDraft; plan?: "recharge" } | undefined;
  ShareChooser: undefined;
  ShareBundles: undefined;
  ShareFiles: { folderId?: string } | undefined;
  Favorites: undefined;
  MyCard: undefined;
  Notes: undefined;
  NoteEdit: { id?: string } | undefined;
  SmartShare: { preselectedFileIds?: string[] } | undefined;
  BookReader: { bookId: string };
  BookDetail: { bookId: string };
  ShareQR: {
    url: string;
    expiresAt: number;
    token: string;
    itemCount: number;
    code: string;
    words: string[];
    mode?: "relay" | "local";
    shortUrl?: string;
  };
};

