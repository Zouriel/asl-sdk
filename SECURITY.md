# ASL SDK security policy

ASL SDK installs and runs a private Linux rootfs inside an Android app. This policy is for reporting security problems in the SDK.

## Quick start

1. Do not publish a suspected vulnerability in an issue.
2. Open a private report through [GitHub Security Advisories](https://github.com/Zouriel/asl-sdk/security/advisories/new).
3. Include reproduction steps, affected versions, and impact.

## What to report

Report issues in archive verification or extraction, PRoot command construction, rootfs-path handling, the optional phone bridge, permission boundaries, or bundled native libraries.

## Handling reports

We will acknowledge a valid report, investigate it, and coordinate a fix and disclosure. Please keep exploit details private until a fix is available.
