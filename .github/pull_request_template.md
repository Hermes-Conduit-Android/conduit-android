## Summary

<!-- What changed and why? Link any related issues. -->

## Testing

<!-- Run `./tools/check.sh` (or `--quick` / `--android` / `--relay`) locally before pushing.
     CI does not run the Android checks on pull requests, so add their result here. -->

- [ ] `./tools/check.sh --repo` (l10n XML, manifest invariants, l10n tool tests)
- [ ] `./tools/check.sh --relay` (if `relay/` changed)
- [ ] `./tools/check.sh --android` (if `app/` or Gradle files changed)
- [ ] On-device smoke check (if UI/platform behavior changed)
