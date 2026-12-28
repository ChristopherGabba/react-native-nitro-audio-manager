# Dependency security maintenance

Reviewed against the npm advisory database and OSV's RubyGems database on
2026-09-13. The authenticated GitHub security dashboard was unavailable, so this
review covers the repository's dependency lockfiles, not secret-scanning or
code-scanning alerts.

The updates remove the vulnerable React Native CLI 18.0.0, update the CLI packages
together to 20.2.0, and upgrade release-it, its changelog plugin, and Turbo.
The Angular changelog preset is an explicit development dependency so the release
tool resolves its compatible API instead of Commitlint's older preset.
Turbo's `pipeline` configuration becomes `tasks`; `envMode: "loose"` preserves
the existing native build environment behavior. Compatible transitive updates
address the remaining npm advisories with published fixes. The CocoaPods lockfile
updates Active Support, Addressable, Concurrent Ruby, JSON, and REXML while keeping
their existing major versions and Bundler 2.6.7.

## Overrides to revisit

| Resolution          | Reason                                                                                          | Removal condition                                     |
| ------------------- | ----------------------------------------------------------------------------------------------- | ----------------------------------------------------- |
| `release-it/undici` | release-it 19.2.4 pins vulnerable Undici 6.23.0; use patched 6.28.x.                            | The release-it dependency uses a patched version.     |
| `xcode/uuid`        | xcode 3.0.1 requests vulnerable UUID 7.x; UUID 11.1.1 retains its required CommonJS `v4()` API. | xcode adopts a patched UUID version.                  |
| `image-size@^1.0.2` | Metro uses image-size 1.2.1; no fixed release exists for the two parser advisories below.       | Metro can use an upstream release fixing both issues. |

## Local image-size mitigation

The Yarn patch in `.yarn/patches/` addresses
[ICNS non-advancing entry lengths](https://github.com/advisories/GHSA-w3rx-r6r6-pgpr)
and [JXL/HEIF non-advancing box sizes](https://github.com/advisories/GHSA-5p2g-fcmc-qvqq).
It rejects ICNS entries and image boxes smaller than their eight-byte headers,
including zero lengths, before those values can control parser loops. This also
rejects zero-size or extended-size container boxes that the existing parser does
not correctly support. Ordinary ICNS, HEIF, and PNG parsing is covered by tests.

The patch is applied to Metro's dependency in both workspaces. It protects this
repository's development/build tooling; it does not change consumers' Metro
dependencies. npm audit and Dependabot still report the two upstream image-size
advisories because the package version remains 1.2.1. These findings have not been
ignored or dismissed. Replace the patch with an upstream fixed release when one
becomes available.

Run `yarn test:security` to check the actual installed dependencies. Malformed
fixtures run in subprocesses with timeouts so a parser regression cannot hang CI.
The tests also check UUID's API compatibility for xcode.

## Verification

- `yarn npm audit --all --recursive --json`: only the two locally mitigated
  image-size advisories remain; dependency paths repeat those findings.
- OSV query of all 45 locked Ruby gems: no advisories remain.
- `yarn test:security`: 13 passing tests.
- `yarn typecheck`, `yarn prepare`, React Native CLI configuration loading, and
  Turbo's Android/iOS dry-run task plans pass.
- Immutable Yarn installation, a release/changelog dry run with publishing
  disabled, and CocoaPods/Active Support/Xcodeproj loading pass.
- Existing `yarn lint` fails on five formatting errors in unchanged source files.
- Existing `yarn test` fails because React Native 0.86 moved its Jest preset to
  `@react-native/jest-preset`, while this repository still configures `react-native`.

Full native builds and the authenticated GitHub alert state were not verified.
