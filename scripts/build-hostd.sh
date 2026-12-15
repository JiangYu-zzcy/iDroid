#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the host bridges' daemon (guest/hostd, arm64e, iOS SDK) into
# build/guest-hostd/idroid-hostd: every .m there, ad hoc signed with the entitlements of all
# its modules (guest/hostd/*.entitlements, merged). The app puts it into the root's
# /usr/libexec at every boot (GuestFiles).
set -eu
cd "$(dirname "$0")/.."
O=build/guest-hostd
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc \
  -framework Foundation guest/hostd/*.m -o "$O/idroid-hostd"
# Merged key by key: an array several modules name (com.apple.private.tcc.allow) holds every
# module's entries (PlistBuddy's Merge would keep the first module's and skip the rest).
python3 - "$O/entitlements.plist" guest/hostd/base.entitlements guest/hostd/*.entitlements <<'EOF'
import plistlib, sys
out, files = sys.argv[1], list(dict.fromkeys(sys.argv[2:]))
merged = {}
for f in files:
    with open(f, "rb") as fh:
        for k, v in plistlib.load(fh).items():
            if isinstance(v, list) and isinstance(merged.get(k), list):
                merged[k] += [x for x in v if x not in merged[k]]
            elif k not in merged:
                merged[k] = v
            elif merged[k] != v:
                sys.exit("build-hostd.sh: %s: %s differs between modules" % (f, k))
with open(out, "wb") as fh:
    plistlib.dump(merged, fh)
EOF
codesign -f -s - --entitlements "$O/entitlements.plist" "$O/idroid-hostd" 2>/dev/null
ls -l "$O/idroid-hostd"
