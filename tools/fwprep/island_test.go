// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/md5"
	"encoding/base64"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/blacktop/go-plist"
)

// gestaltKey is MobileGestalt's obfuscated name for a key: the base64 of the MD5 of
// "MGCopyAnswer" and the name, without padding.
func gestaltKey(name string) string {
	sum := md5.Sum([]byte("MGCopyAnswer" + name))
	return strings.TrimRight(base64.StdEncoding.EncodeToString(sum[:]), "=")
}

func TestIslandGestaltKeys(t *testing.T) {
	if got := gestaltKey("ArtworkTraits"); got != gestaltArtwork {
		t.Errorf("ArtworkTraits is %s, not %s", got, gestaltArtwork)
	}
	if got := gestaltKey("DeviceSupportsDynamicIsland"); got != gestaltIsland {
		t.Errorf("DeviceSupportsDynamicIsland is %s, not %s", got, gestaltIsland)
	}
}

// islandRoot is a root with a phone's MobileGestalt cache (an iPhone 14's artwork) and
// SpringBoard defaults with one setting of the user's.
func islandRoot(t *testing.T, cache bool) string {
	t.Helper()
	root := t.TempDir()
	if cache {
		writeTestPlist(t, filepath.Join(root, gestaltCache), map[string]any{
			"CacheVersion": "TEST",
			"CacheData":    []byte{1, 2, 3, 4},
			"CacheExtra": map[string]any{
				gestaltArtwork: map[string]any{
					"ArtworkDeviceIdiom":       "phone",
					artworkSubType:             uint64(2532),
					"ArtworkDeviceScaleFactor": uint64(3),
				},
				"someOtherAnswer": "kept",
			},
		}, 0o600)
	}
	writeTestPlist(t, filepath.Join(root, springBoardPrefs), map[string]any{"SBUserSetting": true}, 0o600)
	return root
}

func writeTestPlist(t *testing.T, path string, v map[string]any, mode os.FileMode) {
	t.Helper()
	b, err := plist.Marshal(v, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, b, mode); err != nil {
		t.Fatal(err)
	}
}

func readPlist(t *testing.T, path string) map[string]any {
	t.Helper()
	m, _, err := readPlistMap(path)
	if err != nil {
		t.Fatal(err)
	}
	return m
}

func islandAnswers(t *testing.T, root string) (subType uint64, island any, fill any) {
	t.Helper()
	extra := readPlist(t, filepath.Join(root, gestaltCache))["CacheExtra"].(map[string]any)
	subType = extra[gestaltArtwork].(map[string]any)[artworkSubType].(uint64)
	island = extra[gestaltIsland]
	fill = readPlist(t, filepath.Join(root, springBoardPrefs))[islandFillOnGPU]
	return
}

func TestIslandOnOff(t *testing.T) {
	root := islandRoot(t, true)
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	sub, island, fill := islandAnswers(t, root)
	if sub != islandSubType || island != true || fill != true {
		t.Fatalf("on: subtype %d, island %v, fill %v", sub, island, fill)
	}
	cache := readPlist(t, filepath.Join(root, gestaltCache))
	if cache["CacheExtra"].(map[string]any)["someOtherAnswer"] != "kept" || string(cache["CacheData"].([]byte)) != "\x01\x02\x03\x04" {
		t.Fatal("the cache's other contents changed")
	}
	if fi, _ := os.Stat(filepath.Join(root, gestaltCache)); fi.Mode().Perm() != 0o600 {
		t.Fatalf("cache mode %v", fi.Mode().Perm())
	}

	// Again: nothing to change, nothing written.
	before, _ := os.Stat(filepath.Join(root, gestaltCache))
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if after, _ := os.Stat(filepath.Join(root, gestaltCache)); !after.ModTime().Equal(before.ModTime()) {
		t.Fatal("a second run wrote the cache again")
	}

	if err := applyIsland(root, false); err != nil {
		t.Fatal(err)
	}
	sub, island, fill = islandAnswers(t, root)
	if sub != 2532 || island != nil || fill != nil {
		t.Fatalf("off: subtype %d, island %v, fill %v", sub, island, fill)
	}
	if readPlist(t, filepath.Join(root, springBoardPrefs))["SBUserSetting"] != true {
		t.Fatal("the user's SpringBoard setting was lost")
	}
	if _, err := os.Stat(filepath.Join(root, islandStamp)); !os.IsNotExist(err) {
		t.Fatal("stamp left behind")
	}
}

// MobileGestalt writing its cache again (a new Data volume, a stale cache) loses the answers:
// the next run puts them back, and off still restores the iPhone 14's.
func TestIslandCacheRewritten(t *testing.T) {
	root := islandRoot(t, true)
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	fresh := islandRoot(t, true)
	raw, _ := os.ReadFile(filepath.Join(fresh, gestaltCache))
	if err := os.WriteFile(filepath.Join(root, gestaltCache), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if sub, island, _ := islandAnswers(t, root); sub != islandSubType || island != true {
		t.Fatalf("again: subtype %d, island %v", sub, island)
	}
	if err := applyIsland(root, false); err != nil {
		t.Fatal(err)
	}
	if sub, _, _ := islandAnswers(t, root); sub != 2532 {
		t.Fatalf("off: subtype %d", sub)
	}
}

// Before MobileGestalt has written its cache only SpringBoard's default is set; the cache's
// part comes at the next run that finds one.
func TestIslandNoCacheYet(t *testing.T) {
	root := islandRoot(t, false)
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if readPlist(t, filepath.Join(root, springBoardPrefs))[islandFillOnGPU] != true {
		t.Fatal("no fill default")
	}
	fresh := islandRoot(t, true)
	raw, _ := os.ReadFile(filepath.Join(fresh, gestaltCache))
	os.MkdirAll(filepath.Dir(filepath.Join(root, gestaltCache)), 0o755)
	if err := os.WriteFile(filepath.Join(root, gestaltCache), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if sub, island, _ := islandAnswers(t, root); sub != islandSubType || island != true {
		t.Fatalf("subtype %d, island %v", sub, island)
	}
}

// Off on a root it never touched changes nothing, a default the user had set included.
func TestIslandOffUntouched(t *testing.T) {
	root := islandRoot(t, true)
	writeTestPlist(t, filepath.Join(root, springBoardPrefs), map[string]any{islandFillOnGPU: true}, 0o600)
	before, _ := os.ReadFile(filepath.Join(root, gestaltCache))
	if err := applyIsland(root, false); err != nil {
		t.Fatal(err)
	}
	after, _ := os.ReadFile(filepath.Join(root, gestaltCache))
	if string(before) != string(after) {
		t.Fatal("cache changed")
	}
	if readPlist(t, filepath.Join(root, springBoardPrefs))[islandFillOnGPU] != true {
		t.Fatal("the user's own default was taken away")
	}
	// On and off again keeps it too: this did not add it.
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if err := applyIsland(root, false); err != nil {
		t.Fatal(err)
	}
	if readPlist(t, filepath.Join(root, springBoardPrefs))[islandFillOnGPU] != true {
		t.Fatal("the user's own default was taken away after on and off")
	}
}

func TestIslandNotAPhone(t *testing.T) {
	root := t.TempDir()
	writeTestPlist(t, filepath.Join(root, gestaltCache), map[string]any{
		"CacheExtra": map[string]any{gestaltArtwork: map[string]any{"ArtworkDeviceIdiom": "pad", artworkSubType: uint64(2266)}},
	}, 0o600)
	if err := applyIsland(root, true); err == nil {
		t.Fatal("an iPad's cache was taken")
	}
}

// An explicitly disabled SpringBoard fill preference is set to true while the island is on,
// and restored to false when turned off (not removed and not left true).
func TestIslandExistingFillFalse(t *testing.T) {
	root := islandRoot(t, true)
	writeTestPlist(t, filepath.Join(root, springBoardPrefs), map[string]any{
		"SBUserSetting": true,
		islandFillOnGPU: false,
	}, 0o600)
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if got := readPlist(t, filepath.Join(root, springBoardPrefs))[islandFillOnGPU]; got != true {
		t.Fatalf("on: fill %v, want true", got)
	}
	if err := applyIsland(root, false); err != nil {
		t.Fatal(err)
	}
	prefs := readPlist(t, filepath.Join(root, springBoardPrefs))
	v, ok := prefs[islandFillOnGPU]
	if !ok || v != false {
		t.Fatalf("off: fill present=%v value=%v, want false", ok, v)
	}
	if prefs["SBUserSetting"] != true {
		t.Fatal("the user's SpringBoard setting was lost")
	}
}

// Pre-existing DeviceSupportsDynamicIsland answers (absent, false, true) are restored
// faithfully across an on/off cycle.
func TestIslandExistingGestaltAnswer(t *testing.T) {
	cases := []struct {
		name    string
		present bool
		initial bool
	}{
		{name: "absent", present: false},
		{name: "false", present: true, initial: false},
		{name: "true", present: true, initial: true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			root := islandRoot(t, true)
			if tc.present {
				cache := readPlist(t, filepath.Join(root, gestaltCache))
				cache["CacheExtra"].(map[string]any)[gestaltIsland] = tc.initial
				writeTestPlist(t, filepath.Join(root, gestaltCache), cache, 0o600)
			}
			if err := applyIsland(root, true); err != nil {
				t.Fatal(err)
			}
			sub, island, _ := islandAnswers(t, root)
			if sub != islandSubType || island != true {
				t.Fatalf("on: subtype %d, island %v", sub, island)
			}
			if err := applyIsland(root, false); err != nil {
				t.Fatal(err)
			}
			extra := readPlist(t, filepath.Join(root, gestaltCache))["CacheExtra"].(map[string]any)
			if got := extra[gestaltArtwork].(map[string]any)[artworkSubType].(uint64); got != 2532 {
				t.Fatalf("off: subtype %d, want 2532", got)
			}
			v, ok := extra[gestaltIsland]
			if ok != tc.present || (tc.present && v != tc.initial) {
				t.Fatalf("off: island present=%v value=%v, want present=%v value=%v", ok, v, tc.present, tc.initial)
			}
		})
	}
}

// On first enable the restoration stamp is persisted before either guest plist is written.
func TestIslandStampBeforeWrites(t *testing.T) {
	root := islandRoot(t, true)
	var order []string
	orig := writeIslandFile
	t.Cleanup(func() { writeIslandFile = orig })
	writeIslandFile = func(path string, data []byte, mode os.FileMode) error {
		rel, err := filepath.Rel(root, path)
		if err != nil {
			rel = path
		}
		order = append(order, rel)
		return orig(path, data, mode)
	}
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	if len(order) != 3 || order[0] != islandStamp {
		t.Fatalf("write order %v, want %s first", order, islandStamp)
	}
}

// If SpringBoard's plist cannot be decoded after reading a valid MobileGestalt cache,
// neither the cache nor the stamp is written, and disabling leaves the original answers intact.
func TestIslandSpringBoardDecodeFailure(t *testing.T) {
	root := islandRoot(t, true)
	before, err := os.ReadFile(filepath.Join(root, gestaltCache))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, springBoardPrefs), []byte("not a plist"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := applyIsland(root, true); err == nil {
		t.Fatal("expected SpringBoard decode failure")
	}
	after, err := os.ReadFile(filepath.Join(root, gestaltCache))
	if err != nil {
		t.Fatal(err)
	}
	if string(before) != string(after) {
		t.Fatal("MobileGestalt cache was modified despite SpringBoard failure")
	}
	if _, err := os.Stat(filepath.Join(root, islandStamp)); !os.IsNotExist(err) {
		t.Fatal("stamp created despite validation failure")
	}
	if err := applyIsland(root, false); err != nil {
		t.Fatal(err)
	}
	extra := readPlist(t, filepath.Join(root, gestaltCache))["CacheExtra"].(map[string]any)
	if got := extra[gestaltArtwork].(map[string]any)[artworkSubType].(uint64); got != 2532 {
		t.Fatalf("subtype %d, want 2532", got)
	}
	if _, ok := extra[gestaltIsland]; ok {
		t.Fatal("DeviceSupportsDynamicIsland present after failed enable")
	}
}

// If writing SpringBoard's defaults fails after MobileGestalt's cache is updated, the stamp
// is already on disk so disabling restores the original answers and retrying enable keeps them.
func TestIslandPartialEnableWriteFailure(t *testing.T) {
	for _, retry := range []bool{false, true} {
		name := "disable"
		if retry {
			name = "retry_then_disable"
		}
		t.Run(name, func(t *testing.T) {
			root := islandRoot(t, true)
			sbPath := filepath.Join(root, springBoardPrefs)
			failSB := true
			orig := writeIslandFile
			t.Cleanup(func() { writeIslandFile = orig })
			writeIslandFile = func(path string, data []byte, mode os.FileMode) error {
				if failSB && path == sbPath {
					return errors.New("no space left on device")
				}
				return orig(path, data, mode)
			}

			if err := applyIsland(root, true); err == nil {
				t.Fatal("expected SpringBoard write failure")
			}
			if _, err := os.Stat(filepath.Join(root, islandStamp)); err != nil {
				t.Fatalf("stamp missing after partial enable: %v", err)
			}
			if sub, island, fill := islandAnswers(t, root); sub != islandSubType || island != true || fill != nil {
				t.Fatalf("after partial enable: subtype %d, island %v, fill %v", sub, island, fill)
			}

			if retry {
				failSB = false
				if err := applyIsland(root, true); err != nil {
					t.Fatalf("retry enable: %v", err)
				}
				if sub, island, fill := islandAnswers(t, root); sub != islandSubType || island != true || fill != true {
					t.Fatalf("after retry: subtype %d, island %v, fill %v", sub, island, fill)
				}
			}

			// Even if SpringBoard remained unwritable in the non-retry path, disable has
			// nothing to write to SpringBoard and still restores MobileGestalt's cache.
			if err := applyIsland(root, false); err != nil {
				t.Fatalf("disable: %v", err)
			}
			if sub, island, fill := islandAnswers(t, root); sub != 2532 || island != nil || fill != nil {
				t.Fatalf("after disable: subtype %d, island %v, fill %v", sub, island, fill)
			}
			if _, err := os.Stat(filepath.Join(root, islandStamp)); !os.IsNotExist(err) {
				t.Fatal("stamp left behind after restore")
			}
		})
	}
}

// If disabling fails partway through, the stamp stays on disk so a later run finishes restoring.
func TestIslandPartialDisableWriteFailure(t *testing.T) {
	root := islandRoot(t, true)
	if err := applyIsland(root, true); err != nil {
		t.Fatal(err)
	}
	sbPath := filepath.Join(root, springBoardPrefs)
	failSB := true
	orig := writeIslandFile
	t.Cleanup(func() { writeIslandFile = orig })
	writeIslandFile = func(path string, data []byte, mode os.FileMode) error {
		if failSB && path == sbPath {
			return errors.New("no space left on device")
		}
		return orig(path, data, mode)
	}

	if err := applyIsland(root, false); err == nil {
		t.Fatal("expected SpringBoard write failure on disable")
	}
	if _, err := os.Stat(filepath.Join(root, islandStamp)); err != nil {
		t.Fatalf("stamp removed despite incomplete restore: %v", err)
	}
	if sub, island, fill := islandAnswers(t, root); sub != 2532 || island != nil || fill != true {
		t.Fatalf("after partial disable: subtype %d, island %v, fill %v", sub, island, fill)
	}

	failSB = false
	if err := applyIsland(root, false); err != nil {
		t.Fatalf("retry disable: %v", err)
	}
	if sub, island, fill := islandAnswers(t, root); sub != 2532 || island != nil || fill != nil {
		t.Fatalf("after retry disable: subtype %d, island %v, fill %v", sub, island, fill)
	}
	if _, err := os.Stat(filepath.Join(root, islandStamp)); !os.IsNotExist(err) {
		t.Fatal("stamp left behind after completed restore")
	}
}
