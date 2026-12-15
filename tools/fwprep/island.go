// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"

	"github.com/blacktop/go-plist"
)

// The Dynamic Island on the iPhone's firmware, an option of the app's Settings (experimental):
// the app runs `fwprep island` before each boot of the phone, and boots its panel as an
// iPhone 14 Pro's, 1179 x 2556 at 460 ppi (PhoneDisplay.java).
//
// The firmware has the island's code on every iPhone; what decides it is MobileGestalt's
// answers, which its cache keeps (CacheExtra, under each key's obfuscated name: the base64 of
// the MD5 of "MGCopyAnswer" and the key's name, without padding):
//
//	ArtworkTraits.ArtworkDeviceSubType    the screen's artwork, 2556 for an iPhone 14 Pro's
//	DeviceSupportsDynamicIsland           true on a device with the island
//
// With these SpringBoard draws the island, but its idle pill is a CAGainMapLayer: on the
// phone's display its black comes from the display's gain map, which ikernel's framebuffer
// does not carry, so the pill would show only while it moves. SpringBoard's default
// SBAlwaysRenderSystemApertureFillOnGPU has it render the fill into the frame instead.
//
// What it changed is kept in a stamp, persisted before modifying either plist, so that turning
// the option off puts back what was there even after a partial failure. MobileGestalt writes
// its cache at the first boot of a Data volume, and again when it finds it stale: with no cache
// yet, the cache's part waits for the next boot.

const (
	islandStamp      = "private/var/idroid/island.json"
	gestaltCache     = "private/var/containers/Shared/SystemGroup/systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist"
	springBoardPrefs = "private/var/mobile/Library/Preferences/com.apple.springboard.plist"
	gestaltArtwork   = "oPeik/9e8lQWMszEjbPzng" // ArtworkTraits
	gestaltIsland    = "YlEtTtHlNesRBMal1CqRaA" // DeviceSupportsDynamicIsland
	artworkSubType   = "ArtworkDeviceSubType"
	islandSubType    = 2556 // iPhone 14 Pro: 1179 x 2556
	islandFillOnGPU  = "SBAlwaysRenderSystemApertureFillOnGPU"
)

// savedBool records a boolean key's prior state before fwprep set it to true:
// "" means untouched (never seen, or already true); "absent" means the key was not present;
// "false" means it was present and not true.
type savedBool string

const (
	boolUnchanged savedBool = ""
	boolAbsent    savedBool = "absent"
	boolFalse     savedBool = "false"
)

type islandState struct {
	SubType uint64    `json:"subtype,omitempty"` // the cache's ArtworkDeviceSubType before; 0: not changed
	Island  savedBool `json:"island,omitempty"`  // DeviceSupportsDynamicIsland before, when changed
	Fill    savedBool `json:"fill,omitempty"`    // islandFillOnGPU before, when changed
}

// writeIslandFile is overridden in tests to inject write failures and inspect write ordering.
var writeIslandFile = writeFileAtomicMode

type pendingFile struct {
	path string
	data []byte
	mode os.FileMode
}

func (p *pendingFile) write() error {
	if p == nil {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(p.path), 0o755); err != nil {
		return err
	}
	return writeIslandFile(p.path, p.data, p.mode)
}

func islandCmd(args []string) error {
	fl := flag.NewFlagSet("island", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	on := fl.String("on", "", "yes or no")
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 || (*on != "yes" && *on != "no") {
		usage()
	}
	return applyIsland(*root, *on == "yes")
}

// applyIsland makes the root's island what on says, changing nothing where it is already.
func applyIsland(root string, on bool) error {
	stampPath := filepath.Join(root, islandStamp)
	var st islandState
	had := false
	if raw, err := os.ReadFile(stampPath); err == nil {
		if err := json.Unmarshal(raw, &st); err != nil {
			return fmt.Errorf("island stamp: %w", err)
		}
		had = true
	} else if !os.IsNotExist(err) {
		return err
	}
	if !on && !had {
		return nil // never turned on here
	}
	before := st
	gestalt, err := planIslandGestalt(filepath.Join(root, gestaltCache), on, &st)
	if err != nil {
		return fmt.Errorf("MobileGestalt's cache: %w", err)
	}
	sb, err := planIslandSpringBoard(filepath.Join(root, springBoardPrefs), on, &st)
	if err != nil {
		return fmt.Errorf("SpringBoard's defaults: %w", err)
	}
	if on {
		if gestalt == nil && sb == nil && (!had || st == before) {
			return nil
		}
		if !had || st != before {
			b, err := json.Marshal(st)
			if err != nil {
				return err
			}
			if err := os.MkdirAll(filepath.Dir(stampPath), 0o755); err != nil {
				return err
			}
			if err := writeIslandFile(stampPath, b, 0o644); err != nil {
				return err
			}
		}
		if err := gestalt.write(); err != nil {
			return fmt.Errorf("MobileGestalt's cache: %w", err)
		}
		if err := sb.write(); err != nil {
			return fmt.Errorf("SpringBoard's defaults: %w", err)
		}
		fmt.Println("island on")
		return nil
	}
	if err := gestalt.write(); err != nil {
		return fmt.Errorf("MobileGestalt's cache: %w", err)
	}
	if err := sb.write(); err != nil {
		return fmt.Errorf("SpringBoard's defaults: %w", err)
	}
	if err := os.Remove(stampPath); err != nil && !os.IsNotExist(err) {
		return err
	}
	fmt.Println("island off")
	return nil
}

// applySavedBool sets m[key] to true when on (recording its prior state in saved if not yet
// recorded), or restores it from saved when off. Reports whether m changed.
func applySavedBool(m map[string]any, key string, on bool, saved *savedBool) bool {
	v, present := m[key]
	b, _ := v.(bool)
	if on {
		if b {
			return false
		}
		if *saved == boolUnchanged {
			if !present {
				*saved = boolAbsent
			} else {
				*saved = boolFalse
			}
		}
		m[key] = true
		return true
	}
	if !b {
		return false
	}
	switch *saved {
	case boolAbsent:
		delete(m, key)
		return true
	case boolFalse:
		m[key] = false
		return true
	default:
		return false
	}
}

// planIslandGestalt reads MobileGestalt's cache and plans the update to its two answers.
// A cache MobileGestalt has not written yet is left to it.
func planIslandGestalt(path string, on bool, st *islandState) (*pendingFile, error) {
	cache, mode, err := readPlistMap(path)
	if os.IsNotExist(err) {
		return nil, nil
	} else if err != nil {
		return nil, err
	}
	extra, ok := cache["CacheExtra"].(map[string]any)
	if !ok {
		return nil, fmt.Errorf("no CacheExtra")
	}
	artwork, ok := extra[gestaltArtwork].(map[string]any)
	if !ok {
		return nil, fmt.Errorf("no ArtworkTraits")
	}
	if idiom, _ := artwork["ArtworkDeviceIdiom"].(string); idiom != "phone" {
		return nil, fmt.Errorf("not a phone's (ArtworkDeviceIdiom %q)", idiom)
	}
	cur, _ := artwork[artworkSubType].(uint64)
	changed := false
	if on {
		if cur != islandSubType {
			if st.SubType == 0 {
				st.SubType = cur
			}
			artwork[artworkSubType] = uint64(islandSubType)
			changed = true
		}
	} else {
		if st.SubType != 0 && cur == islandSubType {
			artwork[artworkSubType] = st.SubType
			changed = true
		}
	}
	if applySavedBool(extra, gestaltIsland, on, &st.Island) {
		changed = true
	}
	if !changed {
		return nil, nil
	}
	out, err := plist.Marshal(cache, plist.BinaryFormat)
	if err != nil {
		return nil, err
	}
	return &pendingFile{path: path, data: out, mode: mode}, nil
}

// planIslandSpringBoard reads SpringBoard's defaults and plans adding or restoring
// SBAlwaysRenderSystemApertureFillOnGPU.
func planIslandSpringBoard(path string, on bool, st *islandState) (*pendingFile, error) {
	prefs, mode, err := readPlistMap(path)
	if os.IsNotExist(err) {
		if !on {
			return nil, nil
		}
		prefs, mode = map[string]any{}, 0o600
	} else if err != nil {
		return nil, err
	}
	if !applySavedBool(prefs, islandFillOnGPU, on, &st.Fill) {
		return nil, nil
	}
	out, err := plist.Marshal(prefs, plist.BinaryFormat)
	if err != nil {
		return nil, err
	}
	return &pendingFile{path: path, data: out, mode: mode}, nil
}

// readPlistMap reads a property list whose top is a dictionary, and the file's mode.
func readPlistMap(path string) (map[string]any, os.FileMode, error) {
	fi, err := os.Stat(path)
	if err != nil {
		return nil, 0, err
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, 0, err
	}
	m := map[string]any{}
	if _, err := plist.Unmarshal(raw, &m); err != nil {
		return nil, 0, err
	}
	return m, fi.Mode().Perm(), nil
}
