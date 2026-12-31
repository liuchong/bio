# bio for Android

The Android app is a standalone writer and publisher for GitHub-hosted bio
blogs. It has a native activity, navigation bar, system photo picker, encrypted
credential storage and a separate WebView for the public blog. It bundles the
Eliscript editor and Markdown renderer. Drafts stay in the storage of the app
that created them. Removing the app removes those drafts.

## Build and install a development APK

Use Android SDK platform 36, build-tools 36.0.0, a JDK with Java 17 support,
zip, and the Android debug keystore. Set `ANDROID_HOME`, `ANDROID_DEBUG_KEYSTORE`
(the path to that keystore) and `BIO_SITE_URL` (the public blog HTTPS URL).
Run from the checkout.

```sh
npm ci
npm run android
adb -d install -r dist/android/bio.apk
```

The Java activity hosts the packaged editor on
`https://appassets.androidplatform.net/` with cleartext HTTP disabled and
without exposing native objects via `addJavascriptInterface`. The app is
debuggable and intended for the author's trusted device. Do not distribute the
debug APK. **本文** returns to the current article in read-only mode. **浏览**
loads the public site. Android Back dismisses the current overlay or returns to
reading before leaving the app. Only **编辑** and **新建文章** start editing.
**文章** opens the library and **管理** opens settings. A message port carries
the current preset and three colors for the navigation bar. Local appearance
works offline. Use the browser app for Markdown downloads.

## Optional public library

Set `BIO_PUBLIC_REPOSITORY` to a public GitHub repository such as
`octo/writing` before building. `BIO_BRANCH` defaults to `site`. The build
reads a public directory snapshot from GitHub, packages paths and file versions
only, and prefills the repository and branch in the connection dialog. The
phone can then download one article or sync the full library anonymously before
configuring a token (subject to GitHub rate limits). Without this option the
APK starts with local drafts only.

## Publish directly to GitHub

No computer, USB cable or self-hosted server is needed. Tap **连接发布** in the
bottom bar and fill in:

- **仓库** (`owner/repo`), **分支** (defaults to `site`) and **工作流文件**
  (defaults to `publish.yml`).
- Optional **私有草稿库** (`owner/repo`, a separate private repository).
- A **GitHub Fine-grained Personal Access Token** scoped to the content
  repository with **Contents: Read and write** and **Actions: Read** (add
  **Administration: Read and write** only if you manage GitHub Pages from the
  app). Do not put a token into the APK or repository.

The token is typed into a native Android password field and encrypted at rest
using an AES-256-GCM key in **Android Keystore**. It is never sent into the
WebView DOM, JavaScript, `localStorage` or `IndexedDB`. The editor invokes the
same GitHub API client (`engine/studio/github.eli`) over a chunked
`WebMessagePort` bridge (`bio-bridge`); Java validates the method, repository
and GraphQL mutation against the configured repository before sending HTTPS
requests directly to `https://api.github.com`.

Once saved, the button becomes **发布设置**. From there you can update the
token or tap **断开并清除** to wipe the stored token without losing local
drafts. While connected, you can read private repositories, sync all articles,
review diffs, upload images, publish commits, watch GitHub Actions deployment
status, view history, edit site settings and manage Pages directly from the
phone.

To verify, launch without a token, write a draft, preview it, reopen the app,
and confirm that the draft survives a trip to **浏览**. Then enter your
repository and token in **连接发布**, check that the repository tree refreshes,
and inspect the submission dialog before confirming a real post.
