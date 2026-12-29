# Resume work and reuse supplies

## Resume a job

For an unexplained spatial failure, wait until idle and inspect a targeted screenshot before retrying. See `help vision`. Check the cause against status and the actual target.

- On a new session for an existing job, read `call task action=get`. Match the UUID in `flows.jsonl` to the current world and goal. Check status and reconcile uncertain steps (`uncertain` / `needs_check`) with the original UUID before continuing. See `help recovery`.
- Check `node nb state` for current position, hands, free slots, and control state in one call.
- After an interrupted `craft`, check `crafted`, `have`, and `remaining` in the response; re-running `node nb craft <item> <target>` automatically computes only the remaining deficit from live stock.
- For scanned chests, keep the same UUID, `scanId` and item counts. The CLI logs the order in `takes.jsonl` before dispatch. On `take_outcome_unknown` check the worker and both inventories first. With a pending intent, a repeat only checks the original chest within reach. Stop on `needs_check` or `take_recovery_required`. Never replace an uncertain order with a new UUID. For a Flow take, use the parent UUID for status, reconcile and resume.
- Check `script/status.cleanupRequired` after abort. Inspect the active menu, cursor and crafting grid before further input. Never close a foreign screen.
- After a stopped `node nb batch`, inspect `completed` and the failed line. Resolve any uncertain transfer with its saved UUID before running later lines.
- Check `find --best coal iron_ingot` and `more`. Budget the whole batch, including fuel and reserves. Use current-dimension records as leads. Find never opens containers. An empty index does not prove a shortage.
- Use Flow collect to reach an inventory target. If stock appears short, inspect the intended area first. Preview reads memory only. Use the same scanId and runId to resume take. Stop on needs_check and reconcile actual counts before any new order. Confirm access, free space and actual counts at the station.
- For manual retrieval approach the selected container, open it with `@open_station`, check the menu, take the deficit with `container/takeItem` and close the GUI. Verify changes before repeating a transfer.
- At a verified milestone save a useful point with `world/checkpoint/save`. Record remaining work, inventory, location and blockers in the task.

## Reuse scripts

Use the versions returned by `start` or inspect `lib list` once. Check `lib info NAME` and compare `lib source NAME` against the local file. Preserve conflicting versions. Prefer improving an existing routine over adding a duplicate.

Parameterize repeated actions. Include a version, description, parameters, preconditions, stop conditions and a compact verified result. Test before reuse, save with `lib save` and call `run '@NAME'` or `run-async '@NAME' --until 120`. Keep one-off observations out of the library. Report changed routines and their versions. See [library contracts](script-library.md).
