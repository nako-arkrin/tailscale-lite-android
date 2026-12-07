// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package androidvmtest

import (
	"strings"
	"testing"
	"time"
)

const litePackage = "com.arkrin.tailscalelite"

func TestAndroidLiteLaunch(t *testing.T) {
	adb := launchLite(t)
	waitForLiteScreen(t, adb, "the Lite activity", func(s uiScreen) bool {
		return s.pkg() == litePackage
	})
}

func TestAndroidLiteQR(t *testing.T) {
	adb := launchLite(t)
	waitForLiteScreen(t, adb, "the sign-in QR without VPN consent", func(s uiScreen) bool {
		if s.pkg() != litePackage {
			return false
		}
		return s.has(func(n uiNode) bool {
			bounds, err := n.rect()
			return n.Package == litePackage && n.Class == "android.widget.ImageView" &&
				n.Desc == "Scan to sign in" && err == nil && !bounds.Empty()
		})
	})
}

func launchLite(t *testing.T) adbRunner {
	t.Helper()
	if *apkPath == "" {
		t.Skip("set --android.apk or TAILSCALE_ANDROID_APK to run")
	}
	requireNoDebugPolicies(t)
	adb := adbRunner{path: *adbPath, serial: *adbSerial}
	adb.run(t, "wait-for-device")
	adb.run(t, "install", "-r", "-t", *apkPath)
	t.Cleanup(func() { adb.runAllowError(t, "shell", "am", "force-stop", litePackage) })
	if out := adb.shellOutput(t, "pm", "clear", litePackage); strings.TrimSpace(out) != "Success" {
		t.Fatalf("failed to clear Lite app data: %s", out)
	}
	adb.shell(t, "appops", "set", litePackage, "ACTIVATE_VPN", "default")
	adb.run(t, "logcat", "-b", "crash", "-c")
	out := adb.shellOutput(t, "am", "start", "-W", "-n", litePackage+"/com.tailscale.ipn.MainActivity")
	if !strings.Contains(out, "Status: ok") {
		t.Fatalf("Lite activity failed to start: %s", out)
	}
	return adb
}

func waitForLiteScreen(t *testing.T, adb adbRunner, want string, match func(uiScreen) bool) {
	t.Helper()
	for deadline := time.Now().Add(*waitTimeout); time.Now().Before(deadline); {
		s, err := dumpUI(adb)
		if strings.Contains(adb.runOutput(t, "logcat", "-b", "crash", "-d"), litePackage) {
			t.Fatalf("%s crashed while waiting for %s", litePackage, want)
		}
		if err == nil {
			if s.pkg() == vpnDialogsPackage {
				t.Fatalf("Android requested VPN consent before showing %s", want)
			}
			if match(s) {
				return
			}
		}
		time.Sleep(500 * time.Millisecond)
	}
	t.Fatalf("timed out after %v waiting for %s", *waitTimeout, want)
}
