<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/logo-dark.png">
    <img alt="Authio" src=".github/logo-light.png" width="220">
  </picture>
</p>

# authio-kotlin

> Part of **[Authio Lobby](https://authio.com/products/lobby)** —
> Authio's drop-in passwordless authentication. Learn more at
> https://authio.com/products/lobby.

Official **Kotlin / Android SDK** for [Authio](https://authio.com) — the
100% passwordless, multi-org-first auth Platform-as-a-Service.

> Multi-org-first: a single end-user identity can belong to many
> organizations (work, side-project, client #1, client #2…). The SDK
> exposes that everywhere — `AuthioSession.memberships`,
> `listMyOrganizations()`, `switchOrganization()` — without forcing
> users to maintain multiple email aliases.

---

## Modules

| Module                          | What it is                                                                 | Build target |
|---------------------------------|----------------------------------------------------------------------------|--------------|
| `:authio-core`                  | Pure Kotlin/JVM. HTTP, JSON, types, email links, OAuth, sessions. | JVM 17       |
| `:authio-android`               | Android library. Adds Credential Manager passkey, Custom Tabs OAuth, EncryptedSharedPreferences. | `compileSdk` 34, `minSdk` 28 |
| `:examples:jetpack-compose`     | Reference Compose app — sign-in, magic-link, org switching.                | Android app  |

The split keeps `:authio-core` unit-testable on plain JVM (no Android
SDK required) and gives a clean seam if a Kotlin-Multiplatform port
ships later.

---

## Install

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}

// build.gradle.kts (your Android app module)
dependencies {
    implementation("com.authio:authio-android:0.1.0")
}
```

---

## Quickstart

```kotlin
import com.authio.AuthioSession
import com.authio.OAuthProvider
import com.authio.android.AuthioAndroid
import com.authio.android.AuthioStorage

val authio = AuthioAndroid.create(
    context = applicationContext,
    publishableKey = "pk_live_…",
    projectId = "proj_…",
)

// Email a sign-in link; the deep link it returns with becomes a session (below).
authio.sendMagicLink("alice@example.com", redirectUri = "myapp://auth-callback")
val session: AuthioSession = authio.consumeCallback(url)

// Persist across app launches.
val store = AuthioStorage(context)
store.storeSession(session)

// On next app launch:
val cached = store.loadSession() ?: run {
    // Show your sign-in screen.
}
```

### Email link and OAuth

Both leave your app and come back as a deep link with a one-time code.

```kotlin
authio.sendMagicLink("alice@example.com", redirectUri = "myapp://auth-callback")

// or, in a Custom Tab:
authio.startOAuth(OAuthProvider.GOOGLE, redirectUri = "myapp://auth-callback", activity)
```

In the activity that owns the `myapp://auth-callback` intent-filter, hand over
the link from **both** `onCreate` and `onNewIntent`: Android may have closed your
app while the browser was open.

```kotlin
private fun handleLink(intent: Intent?) {
    val url = intent?.data?.toString() ?: return
    if (!authio.isCallback(url)) return
    lifecycleScope.launch {
        store.storeSession(authio.consumeCallback(url))
    }
}
```

- `redirectUri` needs a name after the slashes: `myapp://auth-callback`, not
  `myapp:///auth-callback`.
- A link only works on the device that asked for it, within 15 minutes. This
  stops someone signing a person into the wrong account by sending them a link.

### Passkeys

```kotlin
// Pass passkeyOrigin = "https://example.com" to create().
val created = authio.signUpWithPasskey(email = "alice@example.com", activity = activity)
val session = authio.signInWithPasskey(activity = activity)
```

A passkey belongs to your website, and Android and Authio each check that your
app may use it. Set up all three once:

1. **Authio:** in the dashboard under **Developer → Allowed origins**, add your
   website (`https://example.com`), then choose **Android app** and paste the
   SHA-256 fingerprint of your signing certificate.
2. **Your website:** serve this at
   `https://example.com/.well-known/assetlinks.json` as `application/json`,
   without a redirect:

   ```json
   [{
     "relation": [
       "delegate_permission/common.handle_all_urls",
       "delegate_permission/common.get_login_creds"
     ],
     "target": {
       "namespace": "android_app",
       "package_name": "com.example.app",
       "sha256_cert_fingerprints": ["AB:12:…"]
     }
   }]
   ```
3. **Your app:** pass that website as `passkeyOrigin`.

With Play App Signing, use the fingerprint Play Console shows under **App
signing**, not the one from your upload key. Add your debug certificate too if
you want passkeys in debug builds; `./gradlew signingReport` prints it.

`rp_origin_invalid` means step 1 is missing or has the wrong fingerprint.

### Multi-org flow

```kotlin
val orgs = authio.listMyOrganizations(session)

if (orgs.size > 1 && session.activeOrganization == null) {
    // Show the user a picker.
    val pick = orgs.first()
    val updated = authio.switchOrganization(session, to = pick.organization.id)
    store.storeSession(updated)
}
```

### Verifying a stored session

```kotlin
val stillValid = authio.verify(session)
if (!stillValid) {
    store.deleteSession()
    // Re-prompt for sign-in.
}
```

The current alpha calls `GET /v1/me` to check validity. A future
revision will additionally verify the access-token JWT against the
`/v1/.well-known/jwks.json` endpoint locally to skip the round-trip.

### Sign out

```kotlin
authio.revokeSession(session)
store.deleteSession()
```

---

## Error handling

Every failure surfaces as an `AuthioError` subclass:

```kotlin
try {
    authio.signInWithPasskey(activity)
} catch (e: AuthioError.NoCredentialAvailable) {
    // Show "Create a passkey" CTA
} catch (e: AuthioError.UserCancelled) {
    // User dismissed the system prompt — silently return
} catch (e: AuthioError.Network) {
    // Show retry UI
} catch (e: AuthioError.Api) {
    // Server-side failure — log e.requestId for support
    Log.w("authio", "${e.code} (${e.status}) — req=${e.requestId}")
}
```

All subclasses extend the sealed `AuthioError` so a single
`catch (e: AuthioError)` clause works as a fallback.

---

## Manifest setup

Declare the deep link in your `AndroidManifest.xml`:

```xml
<activity
    android:name=".MainActivity"
    android:exported="true"
    android:launchMode="singleTask">

    <intent-filter android:autoVerify="false">
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.DEFAULT" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data android:scheme="myapp" android:host="auth-callback" />
    </intent-filter>
</activity>
```

`singleTask` returns the person to the `MainActivity` they left instead of
opening a second one.

For passkeys to work the relying-party domain must serve a
`.well-known/assetlinks.json` file authorising your app's signature.
See [Android docs](https://developer.android.com/training/sign-in/passkeys)
for the exact format.

---

## Security notes

* **Sessions live in `EncryptedSharedPreferences`** — AES-256 GCM keys
  backed by Android Keystore. No plaintext on disk.
* **Custom Tabs over WebView** — Custom Tabs share the system browser
  cookie jar, so users get SSO with Chrome / Edge automatically; WebView
  is a separate cookie jar that strands the user.
* **Passkey ceremony JSON is server-issued and server-verified** — the
  SDK never decodes the WebAuthn payload locally. The server is the
  source of truth on RP ID, allowed origins, and challenge expiry.
* **Publishable key in `BuildConfig`** is fine — `pk_…` keys are
  designed to be embedded in client apps; revoke them in the dashboard
  if leaked.

---

## Building

```bash
# Pure-JVM unit tests (no Android SDK needed):
./gradlew :authio-core:test

# Android library + example app (requires the Android SDK installed):
AUTHIO_INCLUDE_ANDROID=true ./gradlew :authio-android:assembleRelease
AUTHIO_INCLUDE_ANDROID=true ./gradlew :examples:jetpack-compose:assembleDebug
```

The default build excludes the Android modules so contributors without
the SDK installed can still run `:authio-core:test`. Set
`authio.includeAndroid=true` in `gradle.properties` (or export
`AUTHIO_INCLUDE_ANDROID=true`) to opt in.

The CI job sets the env var; Android Studio also sets it via the
`local.properties` SDK path.

### Publishing

1. Set the version in `build.gradle.kts` and `AUTHIO_SDK_VERSION`, and merge.
2. Push the tag `vX.Y.Z`.
3. Run **publish-kotlin** in
   [authio_java](https://github.com/Authio-com/authio_java/actions/workflows/publish-kotlin.yml)
   with that tag. It holds the Maven Central credentials for `com.authio`.

---

## License

MIT — see [LICENSE](LICENSE).
