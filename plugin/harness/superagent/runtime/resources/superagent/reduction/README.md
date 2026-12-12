# Reduction's own SuperAgent prompts

These replace the pinned upstream prompts in `../upstream/prompts/` at run time, file for file. A file absent here falls back to the upstream one.

The upstream prompts were written for a team that discusses a product in a group chat and has an agent open small pull requests against one repository. Reduction uses the same orchestrator, workers, tickets and tools for any task a person hands over: research, writing, organising notes, editing cards, analysing files, and code. These prompts keep every upstream mechanism (candidates, routing, subscriptions, acknowledgements, structured questions, reports) and change three things: what work is accepted, what counts as a deliverable, and the assumption that the work lives in a repository behind pull requests.

`../upstream/` is the archive. It stays byte-identical to the pinned commit and its provenance check is unchanged.
