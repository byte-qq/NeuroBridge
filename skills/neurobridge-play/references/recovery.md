# Resume work and reuse supplies

## Resume a job

- On a new session for an existing job, read `call task action=get`. Match the UUID in `flows.jsonl` to the current world and goal. Check status and reconcile uncertain steps with the original UUID before continuing. See `help recovery`.
- Check `find --best coal oak_log` and `more`. Budget the whole batch, including fuel and reserves. Prefer fresh records in the current dimension. Stale entries are leads. An empty index does not prove a shortage.
- Use Flow collect to reach an inventory target. If stock appears short, execution can discover nearby containers. A preview only refreshes existing records. Confirm access, free space and actual counts at the station.
- For manual retrieval approach the selected container, open it with `@open_station`, check the menu, take the deficit with `container/takeItem` and close the GUI. Verify changes before repeating a transfer.
- At a verified milestone save a useful point with `world/checkpoint/save`. Record remaining work, inventory, location and blockers in the task.

## Reuse scripts

Use the versions returned by `start` or inspect `lib list` once. Check `lib info NAME` and compare `lib source NAME` against the local file. Preserve conflicting versions. Prefer improving an existing routine over adding a duplicate.

Parameterize repeated actions. Include a version, description, parameters, preconditions, stop conditions and a compact verified result. Test before reuse, save with `lib save` and call `run '@NAME'` or `run-async '@NAME' --until 120`. Keep one-off observations out of the library. Report changed routines and their versions. See [library contracts](script-library.md).
