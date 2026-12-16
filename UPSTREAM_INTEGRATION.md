# Upstream integration log

Source: `https://github.com/tiann/iDroid` branch `main` (fetched as `refs/remotes/upstream/main`, HEAD `3abbad6` at 2026-12-16 07:25 +08:00).
All merged upstream commits below were cherry-picked with `git cherry-pick -x -s`: the original author is preserved in git history, the source commit SHA is recorded in each commit message, and this fork's committer adds a Signed-off-by. The original upstream branch/PR is listed here.

## Merged into this fork

| Upstream commit | Original author | Upstream branch | PR | Fork commit subject | Why |
| --- | --- | --- | --- | --- | --- |
| 900ecf0 | Everett <everettjf@live.com> | tiann/iDroid main | #2338 | app: offer to prefill the device and version in GitHub’s bug form | bug report UX |
| 828b257 | Everett <everettjf@live.com> | tiann/iDroid main | #2344 | app: allow manual ultra wide selection when iPhone Camera omits it | camera |
| 182f9e1 | Everett <everettjf@live.com> | tiann/iDroid main | #2351 | app: show Android location permission and a recovery path after denial | location permission recovery |
| 2e7a4fe | Everett <everettjf@live.com> | tiann/iDroid main | #2353 | app: offer editable text excerpts when log ZIP uploads fail | logs |
| 6779c56 | Everett <everettjf@live.com> | tiann/iDroid main | #2357 | app: include VPN and Private DNS state in selectable network diagnostics | Safari/network diagnosis |
| 66d9924 | Everett <everettjf@live.com> | tiann/iDroid main | #2360 | app: keep the previous ikernel log tail when reopening to share a failure | crash diagnosis |
| a3eba9d | Everett <everettjf@live.com> | tiann/iDroid main | #2362 | app: move flash and vibrator probes off the cold-start UI thread | startup smoothness |
| 46c4769 | Everett <everettjf@live.com> | tiann/iDroid main | #2364 | fwprep: keep homed available on demand so Home can finish loading | new iPhone/first boot Home loading |
| 1c1263d | Everett <everettjf@live.com> | tiann/iDroid main | #2365 | app: optionally end the iPhone session when swiped out of Recents | lifecycle stability |

## Deliberately deferred / skipped (not blind-merged)

| Upstream commit | Original author | Upstream branch | PR | Decision |
| --- | --- | --- | --- | --- |
| c5efe1f | weishu <twsxtd@gmail.com> | tiann/iDroid main | #2242 | **Deferred**: rebases the whole metal2vulkan/reims-vgpu patch series on December 15 upstream revisions; must rebase this fork's own GPU patches (fetched-blend feedback-loop etc.) and re-run GPU stage before merging. |
| 2d7ffc7 | Everett <everettjf@live.com> | tiann/iDroid main | #2355 | **Deferred**: brightness window-override work overlaps our verified hostd/Android auto-brightness sync path (Brightness.java/WindowBrightness.java + kernel hostlink/registry); adapt carefully and keep auto mode/real values. |
| 2bb7aba + 433de58 | hectorqin; revert by weishu | tiann/iDroid main | #1821 + revert | Skipped: net zero upstream churn. |
| c47c1ea, 3abbad6 | weishu <twsxtd@gmail.com> | tiann/iDroid main | #2250, #2405 | Skipped: upstream PR-review/CI prompt files, not needed for this fork's build or device fixes. |

## Notes
- Upstream HEAD as of this merge: 3abbad6.
- Official releases observed: v0.9 (2026-12-15), beta 0.9-14-g1c1263d.
- PR #1963 (feedback-loop two-plane blend) remains open upstream; this fork has its own rebased version of that patch.
- Our iPhone15 profile, full-screen Dynamic Island, brightness sync, Codemagic workflow and fork README/test-keystore remain fork-local changes.

## Open PR taken selectively

| Source | Original author | Upstream branch | PR / commit | What was taken |
| --- | --- | --- | --- | --- |
| DNS/CNAME + IPv6 fast-fail + DNS forwarding | iamr0s <41138521+iamr0s@users.noreply.github.com> | iamr0s/fix/dns-cname-vpn-passthrough | #2317, commit cca758c8 | kernel/bsd_net.cpp, kernel/bsd_sysctl.cpp, guest/dns/idroid-dns.c, tests/host/socktest.cpp. The PR's NetworkLink.java rewrite was deliberately skipped because this fork already carries upstream #2357 network diagnostics; only the kernel/guest DNS parts are applied. |


| Fast NV12 camera/video copy + socket buffers | Alan Heverton <alanheverton7@gmail.com> | alanheverton/pr/video-nv12-fast-copy | #2313, commit 678ce08a | app/src/dev/idroid/panel/CameraYuv.java, VideoDecoderLink.java, kernel/bsd.cpp, tests/android/CameraYuvTest.java; adapted CameraLink.java to use CameraYuv.copyNv12Direct for interleaved NV12 at rotation 0. The fast path keeps quality, only cuts CPU copy cost (fork commit d133861). |
