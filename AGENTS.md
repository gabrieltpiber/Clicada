# CamApp workflow

- Astra coordinates the work and runs integration checks. Claude Opus 5.6 writes the implementation, tests and fixes. Gemini Neon reviews the feature diff. Astra independently re-reviews the resulting code and verifies the fixes before committing. Report unavailable models instead of silently switching roles.
- Use one branch per feature named `feat/name-of-feature`. Commit coherent, verified changes using Conventional Commits such as `feat:`, `refactor:`, `docs:` and `chore:`. Omit co-author trailers.
- Read the current instructions for each skill before using it. For code changes, have Gemini Neon review the actual feature diff using `thermo-nuclear-code-quality-review`. Ask it to read the skill first, identify structural issues with file and line references, and report the checks it ran. Address material findings and verify the affected behavior. If Neon is unavailable, say so explicitly.
- The primary physical test target is the Samsung Galaxy S23. Distinguish device measurements from estimates and emulator results.
