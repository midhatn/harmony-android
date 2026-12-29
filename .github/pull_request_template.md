<!-- SPDX-License-Identifier: Apache-2.0 -->
## Summary

<!-- Describe what this PR changes and why. Keep each PR scoped to one focused issue/change. -->

- **Linked Issue(s):** Closes #<!-- issue number, or N/A -->
- **Cross-Repo Engine / ABI Link (if applicable):** <!-- e.g. midhatn/harmony-hexagon-v81#<num> or N/A -->

## AI Assistance & Human Accountability

<!-- See AGENTS.md and CONTRIBUTING.md for the AI-Assisted PR policy. -->

- [ ] No AI coding tools were used for this PR.
- [ ] AI coding tools were used (`Tool / Model`: `<!-- e.g., Claude / Gemini / Codex / Copilot -->`) and disclosed via an `Assisted-by:` commit trailer (no AI `Co-authored-by:` trailer).
- [ ] **Human comprehension attestation:** I personally read, tested, and can explain every line and trade-off in this diff without asking an AI.
- [ ] **Human-initiated submission:** This PR was explicitly reviewed and submitted by a human contributor (not an autonomous agent).

## Verification Commands Run (Verbatim)

<!-- Paste the exact local commands you ran and their verbatim observed pass/fail summary. Do not fabricate or extrapolate outputs. -->

```bash
./gradlew :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest \
  :app:lintVitalPlayRelease :app:processPlayReleaseMainManifest --no-daemon
```

- `testPlayDebugUnitTest`: <!-- e.g., PASS (suites=..., tests=..., failures=0, errors=0) -->
- `testSideloadDebugUnitTest`: <!-- e.g., PASS (suites=..., tests=..., failures=0, errors=0) -->
- `lintVitalPlayRelease` & `processPlayReleaseMainManifest`: <!-- e.g., PASS (PLAY_PERMS=12, FORBIDDEN_PERMS_COUNT=0) -->
- `zipalign -c -P 16 4` (if APKs built): <!-- PASS / N/A -->

## Compliance & Hygiene Checklist

- [ ] **Play & Sideload Flavors:** `PLAY_PERMS = 12`, `FORBIDDEN_PERMS_COUNT = 0`, zero GMS/MLKit in `sideload`, and `RECORD_AUDIO` remains strictly foreground-only.
- [ ] **16 KB Page Alignment:** `useLegacyPackaging = false`, `noCompress` preserved for `.so`/`.q4ocr`, and zero EM_QDSP6 skeletons in `lib/`.
- [ ] **Sacred Quran Isolation:** `QuranMushafPipeline` / `Tanzil HQUR` / `SACRED_QURAN_UTHMANI_VERBATIM` paths remain 100% isolated from ordinary Arabic ITN/script normalization.
- [ ] **UX & Scope Discipline:** 3-Option Model Catalog & 5-Item Consumer Settings preserved; no unrelated refactors.
- [ ] **License & Privacy Firewall:** `SPDX-License-Identifier: Apache-2.0` on every new/modified file, LF-only (`CRLF = 0`), zero GPL/AGPL/LGPL/BUSL-1.1/MITNC-1.1/OOML/CC-BY-NC/proprietary code or weights, zero tracked binaries, and zero personal paths/private IPs/serials/tokens.
- [ ] **Human-Only DCO Sign-Off:** Every commit is signed off by a human via `git commit -s` (`Signed-off-by:`).
