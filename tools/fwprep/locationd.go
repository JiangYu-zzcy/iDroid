// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"strings"

	"github.com/blacktop/go-plist"
)

const coreLocationFlags = "System/Library/FeatureFlags/Domain/CoreLocation.plist"

// patchLocationdCohorting turns off CoreLocation's automatic cohort queues on iOS 27.
// Public virtual-iPhone research (vphone-cli's Research/Guest/locationd_27_0_1_startup_race.md)
// documents locationd startup PAC failures and queue hangs with CLAutoCohort enabled on iOS 27;
// disabling the feature flag is a compatibility workaround, not a kernel fix. The workaround is
// behaviour taken from that research; this implementation is iDroid's own and preserves every
// other feature and the file's XML/binary format.
func patchLocationdCohorting(root string) error {
	version, err := rootProductVersion(root)
	if err == nil && !strings.HasPrefix(version, "27.") {
		return nil
	}
	path := filepath.Join(root, coreLocationFlags)
	before, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var flags map[string]any
	if _, err := plist.Unmarshal(before, &flags); err != nil {
		return nil // an unexpected format is left alone rather than breaking boot
	}
	feature, ok := flags["CLAutoCohort"].(map[string]any)
	if !ok {
		return nil
	}
	enabled, hasEnabled := feature["Enabled"]
	if hasEnabled {
		if b, ok := enabled.(bool); ok && !b && feature["DevelopmentPhase"] == nil {
			return nil // already patched
		}
	}
	feature["Enabled"] = false
	delete(feature, "DevelopmentPhase")
	flags["CLAutoCohort"] = feature
	format := plist.XMLFormat
	if bytes.HasPrefix(before, []byte("bplist")) {
		format = plist.BinaryFormat
	}
	after, err := plist.Marshal(flags, format)
	if err != nil {
		return err
	}
	return os.WriteFile(path, after, 0644)
}

// rootProductVersion reads SystemVersion.plist's ProductVersion; "" when it is not available.
func rootProductVersion(root string) (string, error) {
	path := filepath.Join(root, "System/Library/CoreServices/SystemVersion.plist")
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	var version struct {
		ProductVersion string
	}
	if _, err := plist.Unmarshal(data, &version); err != nil {
		return "", err
	}
	return version.ProductVersion, nil
}
