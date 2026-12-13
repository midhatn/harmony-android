<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console — Data Safety Questionnaire Answers

Use these exact responses in **Play Console -> App Content -> Data Safety** for `com.harmony.qwen4`:

| Play Console Question | Exact Answer | Justification |
| :--- | :---: | :--- |
| Does your app collect or share any of the required user data types? | **No** | Zero analytics, zero telemetry, zero crash-reporting SDKs, zero cloud chat servers, zero account sign-in. |
| Is all of the user data collected by your app encrypted in transit? | **N/A** *(if prompted: Yes — HTTPS enforced globally via `network_security_config.xml`)* | Only outbound traffic is user-initiated static HTTPS weight downloads from `huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`. Cleartext HTTP is restricted strictly to `127.0.0.1` / `localhost`. |
| Does your app provide a way for users to request that their data is deleted? | **N/A** (no server-side data exists) | All chats, local flag logs, and downloaded models reside exclusively in app-private device storage and can be cleared in-app or via Android Clear Storage / Uninstall. |
| Does your app contain ads? | **No** | Zero ad SDKs or tracking libraries. |
| Privacy Policy URL | Public URL hosting `play-store/PRIVACY_POLICY.md` | Must be live and reachable over HTTPS (e.g., `https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md`). |

## Permission Audit Summary (`play` Flavor `.aab`)

- **Included Permissions (7 standard):** `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `RUN_USER_INITIATED_JOBS`, `POST_NOTIFICATIONS`, `WAKE_LOCK`.
- **Explicitly Removed (`src/play/AndroidManifest.xml` `tools:node="remove"`):** `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, `com.termux.permission.RUN_COMMAND`.
- **Vendor Optional Native Library:** `<uses-native-library android:name="libcdsprpc.so" android:required="false" />`.
