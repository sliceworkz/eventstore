# Sliceworkz rules

Semgrep rules for what the Sliceworkz repositories agree on, run by every code scan beside the community rules
(`../rules.lock`). Each rule is a `<name>.yaml` with, beside it, a test file of the same name in the rule's language
(`<name>.java`, `<name>.ts`, …) marking the lines it must and must not report with `ruleid:` and `ok:` comments, which
`semgrep --test` checks. A finding of a rule here is reported as `sliceworkz.<folders>.<id>`.
