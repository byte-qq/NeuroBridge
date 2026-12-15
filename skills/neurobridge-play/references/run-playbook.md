# Field projects

Check script versions before use. Adapt coordinates and materials to the current world. See [library contracts](script-library.md) for registration.

## General plan

Use `@field_ground` to inspect the site. Give `@plan_build` v3 a relative plan and a terrain origin. Keep entries disjoint.

| Field | Entry |
|---|---|
| boxes | `[[dx1,dy1,dz1],[dx2,dy2,dz2],"id"]` fills an inclusive volume |
| blocks | `[dx,dy,dz,"id"]` places one full block |
| keepClear | `[dx,dy,dz]` reserves air |
| details | `[dx,dy,dz,"id",{"facing":"north"}]` describes a finishing piece |

Use only the lower cell for a door. Specify stair facing and half. Check detail support, orientation and headroom.

1. Run `$plan = node $mcp run '@plan_build' --file $inputFile | ConvertFrom-Json`. Review the preview, shortages, protected cells and descent.
2. Keep the current plan ID. Another preview can replace it. If `preview.canPrepare` allows vegetation removal, let the builder prepare the site. Use `help build` to build bottom up. Verify the full blocks before adding details.
3. Inspect `node $mcp play fit ($plan.fit | ConvertTo-Json -Depth 10 -Compress)` when fit data exists. Authorize placement only after inspection. Verify actual states and any remaining scaffolding.

## Tower, mosaic and road

- `node $mcp run '@plan_build' kind=tower x=120 y=65 z=-28` previews a hollow tower.
- For horizontal pixel art pass a palette and rows to the mosaic template. Check dimensions and orientation on the ground first.
- For a road start with `{"kind":"road","points":[[120,64,-28],[127,64,-28]],"width":3,"flush":true}`. Inspect the base under gravity blocks. Place support first. Check each segment for gaps and collateral changes.
- For direct builder calls wait for Baritone after `start(planId)`. Inspect `verify` and use the plan’s cleanup only. Restore temporary settings even on timeout.

## Village scouting

Run `@scan_village` once in loaded terrain. If needed, start `explore` through `baritone/command`, check acceptance and rescan after new terrain loads. Stop only your exploration. Verify idle state and approach confirmed candidates safely.

## Storage, equipment and removal

- Check container headroom and access. Keep nearby builds intact. Open the intended chest or barrel before `@store_items` and verify both inventories afterward.
- Refresh the item slot with `findSlot` after each equipment change. Check the equipped item before closing.
- Treat `mc.build.clear(a,b)` as an immediate destructive action. Confirm permission and exact bounds first. Check completion and neighboring cells afterward.
