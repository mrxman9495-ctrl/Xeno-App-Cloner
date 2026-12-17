# XENO App Cloner v1.2
By XENO Technology. Separate logo: gold + cyan overlapping app squares with X.

## Features
- Installed app list with search, version, size, split count
- **Clone APK (experimental)**: repackages an app with a new package name
  (`<package>.xeno`), patches binary AndroidManifest.xml (package, provider
  authorities, custom permissions, taskAffinity, sharedUserId, label + " 2")
  and resources.arsc package name, re-signs on-device with APK Signature
  Scheme v2 using an AndroidKeyStore RSA key. Clone installs beside the
  original with fully separate data / account.
- **APK Backup / Extract**: copies base + split APKs to
  Downloads/XenoCloner/<app>/, share sheet included.
- **Clone Shortcut**: pinned home-screen shortcut "<App> 2" (same data —
  labelled honestly in-app).
- **Dual App Guide**: per-manufacturer steps (Samsung Dual Messenger,
  Xiaomi Dual Apps, Oppo/Realme/OnePlus Clone Apps, vivo App Clone,
  Infinix/Tecno XClone) + tries to open the right settings screen.
- **Work Profile** guidance + profile detection: real data isolation,
  works for every app.

## Honest limits
- Banking/payment, DRM (Netflix), anti-cheat games: clone will not work
  (signature checks). Use Dual App / Work Profile for those.
- Split-APK apps: clone uses base APK only, may not install/run.
- Google sign-in / Play Services / Firebase may break in clones.
- Debug-signed (own keystore key generated on device); install permission
  ("install unknown apps") needed for clones.
- QUERY_ALL_PACKAGES used to list apps (sideload app, not Play Store).

Package: com.xeno.appcloner, minSdk 26, targetSdk 34, versionCode 1 / 1.0

## v1.0 update (max clone support)
- Same-length clone package name (e.g. com.whatsapp -> com.whatsapx) so
  package references inside dex/native/assets can be renamed in place;
  class-name strings left untouched. Far more apps run as clones.
- Split APKs merged into clone: native libs (16KB aligned), assets, dex, res.
- Known-problem detection (banking/payment, DRM, anti-cheat, Google apps,
  WhatsApp note) + in-app "which apps clone / won't" guide (Bangla).
- System-app toggle. Target device Galaxy A07 (SM-A075F, Android 17,
  One UI): Samsung Dual Messenger guide, targetSdk 34 installs fine.

## v1.1 update (large split apps, e.g. Muse)
- Streaming clone engine: entries processed one at a time, zip + v2 signing
  streamed in 1MB chunks. Cloning a 200-400MB split app no longer loads the
  whole APK into RAM (v1.0 could OOM on Galaxy A07-class phones).
- Split merge improved: preferred-ABI native libs only (16KB aligned),
  feature-split dex renumbered, assets/META-INF/services merged, config-split
  res skipped (no matching arsc entries), free-space check, progress in MB,
  result verified (manifest + classes.dex present).
- Manifest: split requirements stripped (isSplitRequired/requiredSplitTypes/
  splitTypes) so merged clone installs; authorities, custom permissions,
  deep-link scheme/host, meta-data, queries and process references renamed;
  component class names untouched.
- Faster same-length package rename; huge media/model assets skipped.
- Muse/Meta AI + Firebase/Google-services detection with honest warning:
  clone should install, but login/push may fail signature checks; Dual App /
  Work Profile is the reliable path for a second Muse account.
- versionCode 2 / 1.1, Galaxy A07 Android 17 target.

## v1.2 update (split clone + root mode + crash guidance)
- Split-mode clone: base + every split rewritten separately (package,
  authorities, permissions, meta-data renamed; split attrs kept) and
  installed as one PackageInstaller session. Preserves split resources.arsc,
  density/language resources, native libs, feature dex — fixes merged-clone
  crashes on big split apps like Muse.
- Optional Root Mode (default OFF, confirmation dialog): detects
  KernelSU/Magisk/APatch + su, requests grant, installs clones via
  `pm install-multiple`, reads/copies split APKs via root, clears clone
  data, grants clone permissions, force-stop + launch. Temporary
  jailbreak root lost on restart (warned in-app). Never copies private data.
- Crash guidance in-app: split mode first, clear data/permissions, then
  signature-check explanation + Samsung Secure Folder steps (A07) /
  Work Profile as the reliable second-account path for Muse.
- versionCode 3 / 1.2.
