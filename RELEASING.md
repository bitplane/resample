# Releasing

```sh
git tag v0.1.0
git push origin v0.1.0
```

`.github/workflows/release.yml` then builds an APK and an App Bundle signed with the release key,
publishes the APK as a GitHub Release, and sends the bundle to Play's internal testing track as a
draft. Roll it out from the Play Console. The Play step is skipped, with a warning, until
`PLAY_SERVICE_ACCOUNT_JSON` is set.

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
   "Release apps to testing tracks". Access to other apps doesn't carry over. Then
   `gh secret set --env release PLAY_SERVICE_ACCOUNT_JSON < key.json` and delete the file.
4. **Play policy forms.** App content: privacy policy, data safety, target audience, content
   rating.
