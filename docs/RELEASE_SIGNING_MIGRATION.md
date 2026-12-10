# Release signing migration

The app's already-installed copies accept updates only when the APK is signed by a compatible signing certificate. Do not generate a new keystore for a routine release.

## Preserve the current update certificate

The current release certificate comes from `app/debug.keystore`. For the first migration, place that exact keystore in GitHub Actions Secrets, then remove the repository copy only after a successful test build.

Create these repository secrets under **Settings → Secrets and variables → Actions**:

- `ANDROID_KEYSTORE_BASE64`: Base64 contents of the existing `app/debug.keystore`.
- `ANDROID_KEYSTORE_PASSWORD`: current keystore password (`android`).
- `ANDROID_KEY_ALIAS`: current alias (`androiddebugkey`).
- `ANDROID_KEY_PASSWORD`: current key password (`android`).

Linux:
```sh
base64 -w 0 app/debug.keystore
```

macOS:
```sh
base64 < app/debug.keystore | tr -d '\n'
```

Paste the Base64 output into the secret value; never commit it or put it in chat. The workflow prefers the secret-provided keystore and currently falls back to the repository file until the secret is configured.

## Security limitation

The existing keystore has already been committed to a public repository and uses the standard Android debug-keystore credentials. Moving it to Actions Secrets prevents further routine exposure in future source revisions, but cannot make the already-disclosed private key secret again. A genuine signing-key rotation needs a separately tested APK Signature Scheme v3 proof-of-rotation strategy and compatibility testing for Android 8/8.1 (API 26/27); do not simply replace the keystore, because existing installations may reject the update.
