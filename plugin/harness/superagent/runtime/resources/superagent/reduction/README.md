# Reduction's own SuperAgent prompts

These replace the pinned upstream prompts in `../upstream/prompts/` at run time, file for file. A file absent here falls back to the upstream one.

The upstream prompts were written for a team that discusses a product in a group chat and has an agent open small pull requests against one repository. Reduction uses the same orchestrator, workers, tickets and tools for any task a person hands over: research, writing, organising notes, editing cards, analysing files, and code. These prompts keep the mechanisms a single person on the desktop uses (candidates, routing, handbacks, structured questions, reports), drop the GitHub team, review and chat-group text, and change three things: what work is accepted, what counts as a deliverable, and the assumption that the work lives in a repository behind pull requests.

`../upstream/` originally came from upstream and is now maintained by Reduction.
