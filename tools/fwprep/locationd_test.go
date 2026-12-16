// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestPatchLocationdCohorting(t *testing.T) {
	root := t.TempDir()
	versionDir := filepath.Join(root, "System/Library/CoreServices")
	if err := os.MkdirAll(versionDir, 0755); err != nil {
		t.Fatal(err)
	}
	version, err := plist.Marshal(map[string]any{"ProductVersion": "27.2.1"}, plist.XMLFormat)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(versionDir, "SystemVersion.plist"), version, 0644); err != nil {
		t.Fatal(err)
	}
	flagsDir := filepath.Join(root, "System/Library/FeatureFlags/Domain")
	if err := os.MkdirAll(flagsDir, 0755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(flagsDir, "CoreLocation.plist")
	input, err := plist.Marshal(map[string]any{
		"OtherFeature": map[string]any{"Enabled": true},
		"CLAutoCohort": map[string]any{"DevelopmentPhase": "FeatureComplete"},
	}, plist.XMLFormat)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, input, 0644); err != nil {
		t.Fatal(err)
	}
	if err := patchLocationdCohorting(root); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var got map[string]any
	if _, err := plist.Unmarshal(data, &got); err != nil {
		t.Fatal(err)
	}
	feature, _ := got["CLAutoCohort"].(map[string]any)
	if enabled, _ := feature["Enabled"].(bool); enabled {
		t.Fatalf("CLAutoCohort.Enabled = true, want false")
	}
	if _, ok := feature["DevelopmentPhase"]; ok {
		t.Fatalf("DevelopmentPhase should have been removed")
	}
	other, _ := got["OtherFeature"].(map[string]any)
	if enabled, _ := other["Enabled"].(bool); !enabled {
		t.Fatalf("unrelated feature was changed")
	}
}
