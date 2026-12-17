# Implementation roadmap

Each row is a reviewable increment. First discuss scope and iOS parity with
maintainers through their feature-request process. Start each contribution
from master and include its tests and relevant feature documentation.

| Order | Deliverable | Exit criteria |
| --- | --- | --- |
| 1 | **Quick Assistant** extends the existing provider with compact and expanded layouts for Open, New Chat and Talk. | Existing placements upgrade in place. Voice follows the foreground permission flow. Verify API 26 and a current launcher. |
| 2 | Add per-instance configuration, appearance and privacy settings. Start with follow-app, light and dark themes. Consider custom accents after contrast testing. | Two instances retain independent settings through resize, process death and app update. Cancel, deletion and invalid IDs have tests. |
| 3 | **Agent Dock** shows a bounded selection of saved agent shortcuts from the authorized roster. Default to generic labels until opted in. | Resolve canonical bot chats after sign-in and unlock. Reject stale selections and scope mismatches. |
| 4 | **Agent Overview** shows cached roster and work counts, plus time of last observation where useful. | Distinguish offline, stale and unknown from idle. Verify no extra requests or background jobs. |
| 5 | **Pulse Feed** shows a bounded, read-only summary and opens Pulse in the app. Start with counts. Consider optional previews only after privacy review. | Confirm no feed mutations from render, per-scope invalidation and usable empty/offline states. |
| 6 | **Command Center** lets users choose and order supported actions and summaries per instance. | Reuse the existing projection and action contracts. Test compact layouts, conflicting selections and two differently configured instances. |

Keep assistant selection tied to saved account/profile IDs. Defer resume
titles until scoped session identity and privacy behavior are tested. Keep
approvals, command execution and other mutations in the authenticated app.
