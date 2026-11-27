# Releasing

```sh
git tag v0.1.0
git push origin v0.1.0
```

`.github/workflows/release.yml` then builds an APK and an App Bundle signed with the release key,
publishes the APK as a GitHub Release, and publishes the bundle to Play's production track: it goes
live once Google's review passes. The Play step is skipped, with a warning, until
`PLAY_SERVICE_ACCOUNT_JSON` is set. If the upload fails (Play refuses it when anything was saved in
the Console meanwhile), it retries by itself; "Re-run failed jobs" then repeats only the upload.

The version code comes from the tag: `major * 10000 + minor * 100 + patch`. Tags must keep going
up.

## One-off setup

1. **GitHub.** Create an environment called `release` that only `v*.*.*` tags can use. (Private
   repos on the free plan don't have environments' protection; check it's available.) Then:

   ```sh
   gh secret set --env release SIGNING_KEYSTORE_BASE64 < <(base64 -w0 path/to/keystore)
   gh secret set --env release SIGNING_KEYSTORE_PASSWORD
   gh secret set --env release SIGNING_KEY_ALIAS --body <alias>
   gh secret set --env release SIGNING_KEY_PASSWORD
   ```

2. **Play App Signing.** When creating the app, give Play a copy of the release key (export it
   with the PEPK tool the Console offers) rather than letting Play make its own. Then the GitHub
   APK and Play installs are signed alike and can upgrade each other.
3. **Service account.** In Users and permissions, give the account access to *this app* with
   "Release to production, exclude devices, and use Play App Signing". Access to other apps doesn't carry over. Then
   `gh secret set --env release PLAY_SERVICE_ACCOUNT_JSON < key.json` and delete the file.
4. **Play policy forms.** App content: privacy policy, data safety, target audience, content
   rating.
