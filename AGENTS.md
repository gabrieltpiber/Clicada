# clicada workflow

- Astra coordinates the work, runs integration checks and commits verified changes. Claude Opus 5.6 writes the implementation, tests and fixes. Astra steps in for hands-on review or coding only when something has gone seriously wrong.
- For code changes, have DeepSeek V4.1 Flash through OpenCode (`opencode-go/deepseek-v4.1-flash`) review the actual feature diff first. Use parallel reviewers with distinct scopes when useful. Have Opus address material findings, then have Gemini Neon independently re-review the resulting diff against the original findings and check for regressions before committing.
- Read the current instructions for each skill before using it. Ask every reviewer in both passes to read and apply `thermo-nuclear-code-quality-review`, cite files and line numbers for structural issues, and report the checks they ran. Resolve material findings and verify the affected behavior. Report unavailable models without silently switching roles.
- Use one branch per feature named `feat/name-of-feature`. Commit coherent, verified changes using Conventional Commits such as `feat:`, `refactor:`, `docs:` and `chore:`. Omit co-author trailers.
- The primary physical test target is the Samsung Galaxy S23. Distinguish device measurements from estimates and emulator results.
