# Guard movement safety

Status: implemented for the guard's own movement. A general hazard layer is **not** planned.

## What was proposed first, and why it was dropped

The first draft of this note argued for a client-side reflex layer covering lava, fire, falls,
drowning and suffocation. That was wrong for a boring reason: Baritone already solves most of it.

| Hazard | Covered by |
|---|---|
| Lava on a route | Baritone does not path through lava |
| Falls on a route | Baritone keeps to `maxFallHeightNoWater` |
| Drowning while mining under water | Baritone surfaces for air |
| Falling blocks while digging | task-specific, the agent sees the drops |

Across five in-game acceptance runs of the combat guard there was not one death from lava, fire or a
fall; every death was a mob. Building a five-hazard layer would have guarded a risk we never observed,
in the one place where the existing pathfinder is already watching - and it would have put a second
navigator next to Baritone, which is exactly the kind of thing that fights the agent's plan.

An agent that wants a safe route should ask Baritone for one.

## Why the guard still needs protection

The guard is the one thing that takes the player off Baritone's route. During a fight it pauses
Baritone and drives movement itself, in straight lines:

- `flee` sprints away from a creeper with no idea what is behind the player;
- `retreat` backpedals away from a mob with no idea what is behind the player;
- `approach` walks straight at a shooter, ledge or no ledge.

Baritone cannot help here: it is paused precisely so the fight can own the controls. Lava behind the
player and a creeper in front is a case the pathfinder would have avoided and the guard would have
walked into.

## What was built

`EscapeRoute` is the pure part: it ranks candidate headings and never path-finds.

```java
record Candidate(double yaw, boolean lethal, double drop) {}
```

- Candidates are tried in the order "straight away", then +45, -45, +90, -90 degrees.
- A heading is acceptable when it is not lava or fire and its drop is within `combatSafeFall`.
- If nothing is fully safe, the smallest drop inside `riskyFall` wins: a fall the player survives
  beats the blast it is running from. `riskyFall` is `min(combatMaxFall, health / 2 + 3)`, so a fall
  may cost at most half the remaining health and never more than ten blocks by default.
- If every heading is lava, or every drop is deeper than that, `pick` returns -1 and the guard stays
  put: standing still next to a mob is survivable, and a fall that cannot be survived is not.

`CombatGuard` supplies the world half, one step deep:

- `probe` reads the cell 1.2 blocks along the heading at feet and head height, then walks down the
  column to the first floor, counting the drop; water counts as a safe landing (drop 0), lava does
  not;
- `flee` picks among five headings and logs `escape: detoured` when the direct one was blocked, or
  `held position: boxed in by lava` / `no survivable escape` when it stays;
- `retreat` only backpedals while the block behind is acceptable;
- `approach` refuses a lethal first step and stands its ground instead.

`combatSafeFall` defaults to 3, which is where vanilla fall damage starts; `combatMaxFall` defaults
to 10 and bounds the desperate case.

## Limits, stated on purpose

- One step of look-ahead. It prevents walking into lava, not long detours around a lava lake.
- No block breaking to make an escape, no lava buckets, no water buckets.
- Powder snow, sweet berry bushes, cobwebs and scaffolding are not hazards here; walking into them is
  survivable and the agent can fix it later.
- The guard still does not manage Baritone's route: when the fight ends, the task resumes on the path
  it had before, which may now be behind the player. That is Baritone's problem, and it re-plans.

## Tests

`EscapeRouteTest`, nine cases, no client needed:

- keeps the direct away heading when the way is clear;
- takes +45 when lava is straight behind;
- prefers a 2-block drop over an 8-block one when nothing is flat;
- takes the smallest unsafe drop when nothing is safe but something is survivable;
- refuses a fall it cannot survive, and returns -1 when every heading is lava;
- a 4-block drop is rejected at `combatSafeFall = 3`, a 3-block drop is allowed;
- `riskyFall` stays inside half the health and inside the cap;
- yaw offsets wrap correctly across +-180;
- yaw 0 faces +Z and -90 faces +X, matching the heading maths used for aiming.

## Acceptance in game

1. **Creeper with lava behind** - creeper in front at 3 blocks, lava directly behind the player.
   Expect `escape: detoured`, the player moves at an angle, `health` shows no burn damage.
2. **Cliff behind while retreating** - low health, mob in front, a six-block drop behind. Expect
   `held position: drop behind`, the player stops moving and keeps fighting.
3. **Shooter across a ravine** - skeleton at 9 blocks with a ravine between. Expect
   `held position: drop ahead` and no walk-off, then `stand down: engagement timeout`.
4. **No false positives** - a minute of ordinary fighting on flat ground produces no `held position`
   events and no `escape: detoured`.
