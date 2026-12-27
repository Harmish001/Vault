import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from "react";
import { AppState, Image, Linking, Modal, Pressable, StyleSheet, Text, View } from "react-native";
import * as LocalAuthentication from "expo-local-authentication";
import { allowScreenCaptureAsync, preventScreenCaptureAsync } from "expo-screen-capture";
import { useSettings } from "../storage/settings";
import { colors, fonts } from "../theme";

type Ctx = {
  locked: boolean;
  noDeviceLock: boolean;
  /** Wrap anything that opens another full-screen Android activity (scanner, file picker). */
  runExternal: <T>(fn: () => Promise<T>) => Promise<T>;
  /**
   * True while the app is coming back from long enough away to re-lock, but the "active" event
   * that sets `locked` hasn't arrived yet. Deep links can be delivered in that gap.
   */
  relockDue: () => boolean;
  /** Bypass lock to directly open reading mode (e.g. from currently reading widget). */
  bypassLock: () => Promise<void>;
};
const LockContext = createContext<Ctx>({
  locked: true,
  noDeviceLock: false,
  runExternal: (fn) => fn(),
  relockDue: () => true,
  bypassLock: async () => {},
});
export const useLock = () => useContext(LockContext);

export function LockProvider({ children }: { children: React.ReactNode }) {
  const { ready, settings } = useSettings();
  const [locked, setLocked] = useState(true);
  const [noDeviceLock, setNoDeviceLock] = useState(false);
  const leftAt = useRef<number | null>(null);
  const busy = useRef(false);
  const external = useRef(0);
  const lastUnlockedAt = useRef<number>(0);

  const runExternal = useCallback(async <T,>(fn: () => Promise<T>): Promise<T> => {
    external.current++;
    try {
      return await fn();
    } finally {
      // keep the guard briefly: the "active" event can arrive just after the promise settles
      setTimeout(() => {
        external.current--;
      }, 1000);
    }
  }, []);

  const unlock = useCallback(async () => {
    if (busy.current) return;
    busy.current = true;
    try {
      const level = await LocalAuthentication.getEnrolledLevelAsync();
      if (level === LocalAuthentication.SecurityLevel.NONE) {
        // No fingerprint, PIN, pattern or password on the phone: nothing to check against.
        setNoDeviceLock(true);
        lastUnlockedAt.current = Date.now();
        leftAt.current = null;
        setLocked(false);
        return;
      }
      setNoDeviceLock(false);
      const res = await LocalAuthentication.authenticateAsync({
        promptMessage: "Unlock DocVault",
        disableDeviceFallback: false, // allows the phone's PIN / pattern, not only biometrics
      });
      if (res.success) {
        lastUnlockedAt.current = Date.now();
        leftAt.current = null;
        setLocked(false);
      }
    } catch {
      // stay locked; the Unlock button lets the person retry
    } finally {
      // Keep guard briefly so the immediate "active" transition from biometric dialog dismissal doesn't re-lock
      setTimeout(() => {
        busy.current = false;
      }, 800);
    }
  }, []);

  const bypassLock = useCallback(async () => {
    try {
      await LocalAuthentication.cancelAuthenticate();
    } catch {}
    busy.current = false;
    lastUnlockedAt.current = Date.now();
    leftAt.current = null;
    setLocked(false);
  }, []);

  // Cold start.
  useEffect(() => {
    if (!ready) return;
    if (!settings.lockEnabled) {
      setLocked(false);
      return;
    }
    // If launched to read a book directly from widget/notification, bypass unlock
    Linking.getInitialURL()
      .then((url) => {
        if (url && (url.includes("widget/book") || url.includes("book/read") || url.includes("book/open"))) {
          lastUnlockedAt.current = Date.now();
          leftAt.current = null;
          setLocked(false);
          return;
        }
        unlock();
      })
      .catch(() => {
        unlock();
      });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ready, settings.lockEnabled]);

  // Re-lock after the app has been away longer than the chosen grace period.
  useEffect(() => {
    const sub = AppState.addEventListener("change", (state) => {
      if (state === "background") {
        if (!busy.current && external.current === 0) leftAt.current = Date.now();
      } else if (state === "active") {
        if (busy.current || external.current > 0) return; // returning from our own system screen
        // Suppress re-locking if just authenticated (prevent biometric dismiss race)
        if (Date.now() - lastUnlockedAt.current < 2500) {
          leftAt.current = null;
          return;
        }
        const away = leftAt.current;
        leftAt.current = null;
        if (settings.lockEnabled && away !== null && Date.now() - away > settings.lockAfterSec * 1000) {
          setLocked(true);
          unlock();
        }
      }
    });
    return () => sub.remove();
  }, [settings.lockEnabled, settings.lockAfterSec, unlock]);

  const relockDue = useCallback(
    () => settings.lockEnabled && leftAt.current !== null && Date.now() - leftAt.current > settings.lockAfterSec * 1000,
    [settings.lockEnabled, settings.lockAfterSec]
  );

  // Hide content in the app switcher and block screenshots.
  useEffect(() => {
    if (settings.blockScreenshots) preventScreenCaptureAsync().catch(() => undefined);
    else allowScreenCaptureAsync().catch(() => undefined);
  }, [settings.blockScreenshots]);

  return (
    <LockContext.Provider value={{ locked, noDeviceLock, runExternal, relockDue, bypassLock }}>
      {children}
      {ready && settings.lockEnabled && locked ? (
        <View style={styles.overlay} pointerEvents="auto">
          <Image source={require("../../assets/logo-mark.png")} style={styles.logo} />
          <Text style={styles.title}>DocVault</Text>
          <Text style={styles.sub}>Your documents are locked.</Text>
          <Pressable onPress={unlock} style={styles.button} accessibilityRole="button">
            <Text style={styles.buttonText}>Unlock</Text>
          </Pressable>
        </View>
      ) : null}
    </LockContext.Provider>
  );
}

const styles = StyleSheet.create({
  overlay: {
    ...StyleSheet.absoluteFillObject,
    backgroundColor: colors.primaryDark,
    alignItems: "center",
    justifyContent: "center",
    padding: 32,
    zIndex: 99999,
    elevation: 99999,
  },
  logo: { width: 96, height: 96, borderRadius: 22, marginBottom: 20 },
  title: { fontFamily: fonts.title, fontSize: 32, color: colors.onPrimary },
  sub: { fontFamily: fonts.body, fontSize: 16, color: colors.onDarkMuted, marginTop: 6, marginBottom: 32 },
  button: { backgroundColor: colors.accent, paddingHorizontal: 40, paddingVertical: 14, borderRadius: 14 },
  buttonText: { fontFamily: fonts.semibold, fontSize: 17, color: colors.onPrimary },
});
