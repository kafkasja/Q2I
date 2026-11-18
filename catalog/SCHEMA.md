# Package catalog format

One JSON file per OS build: `catalog/<device>-<ro.build.display.id>-vros<ro.vros.build.version>.json`,
for example `catalog/hollywood-UP1A.231005.007.A1-vros209.json`.

Q2I picks the catalog whose `osBuild` matches `ro.build.display.id` (and `device`, when set), preferring
the one whose `vrosBuild` matches exactly, then the newest. Q2I refuses to change packages on a build that
has no catalog. When the chosen catalog was verified on a different Horizon OS version (for example a v209
catalog on v210, which shares the build id), Q2I shows "Catalog verified on v209, you're on v210" and never
re-applies changes automatically after a drift check; the user can still apply them by hand.

Packages that are not in the catalog are treated as `protected`, with one exception: an app the user
installed (not a system app) may be put into deep sleep, never disabled. A catalog entry, including its
`protected` flag, always wins over that exception.

The bundled catalogs also decide two other things: the Library hides packages in the `setup`,
`environment` and `system` categories, and the "Update when Q2I supports it" plan opens the update window
only when a catalog for a newer `vrosBuild` than the installed one is bundled.

The state files Q2I writes on the headset are described in PLAN.md section 9.

```jsonc
{
  "schema": 1,
  "device": "hollywood",                 // ro.product.device
  "osBuild": "UP1A.231005.007.A1",       // ro.build.display.id
  "vrosBuild": 209,                      // ro.vros.build.version
  "packages": [
    {
      "id": "com.oculus.explore",        // package name
      "label": "Explore",                // short human name
      "category": "horizon",             // see categories below
      "description": "The Explore feed of videos, posts and promoted apps.",
      "breaks": "The Explore tab in the menu will not open.",   // what stops working when disabled
      "risk": "safe",                    // safe | low | medium | high | critical
      "protected": false,                // true = Q2I never disables or deep-sleeps it
      "allowed": ["disable", "sleep"],   // actions Q2I may offer: "disable", "sleep"
      "profiles": {                      // what each profile does: "disable" | "sleep" | "keep"
        "minimal": "disable",
        "balanced": "disable"
      },
      "reenableOnDemand": false          // true = Q2I re-enables it when the user opens the feature
    }
  ]
}
```

## Categories

| id | Meaning |
|---|---|
| `horizon` | Horizon Worlds, Explore, Horizon feed content |
| `promotions` | Ads, promotions, "quick promotion" and nudges |
| `telemetry` | Metrics, logging, analytics, crash and federated-computing uploads |
| `social` | Friends, parties, chats, messenger, sharing |
| `store` | Meta Store and purchases |
| `media` | Browser, TV, media player, gallery, file viewer |
| `link` | Air Link, Quest Link, casting, PC link |
| `assistant` | Voice commands and the assistant |
| `environment` | Home environments and their assets |
| `setup` | First-time setup, tutorials, onboarding |
| `system` | Shell, runtime, input, tracking, guardian, settings, account, updater, Android core |
| `other` | Anything else |

## Actions

- **disable**: `pm disable-user --user 0 <pkg>`. The app can't run at all. Undo: `pm enable <pkg>`.
- **sleep** ("deep sleep"): `am set-standby-bucket <pkg> restricted` plus
  `cmd appops set <pkg> RUN_ANY_IN_BACKGROUND ignore`. The app still opens when the user
  launches it, but it can't run in the background. Undo: restore the original bucket and
  `cmd appops set <pkg> RUN_ANY_IN_BACKGROUND default`. Verified on the headset on 2026-11-18.

## Risk levels

- `safe`: only removes content or nags.
- `low`: removes an optional feature the user might want later.
- `medium`: removes a feature some people rely on (Store, Link, Browser).
- `high`: may affect core flows such as login, casting or updates. Never in a profile.
- `critical`: shell, runtime, tracking, input, guardian. Always `protected: true`.
