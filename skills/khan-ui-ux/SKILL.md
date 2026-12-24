---
name: khan-ui-ux
description: Compose Material 3 screens for KHAN-AI - overflow menu, Model Hub views, welcome dialog, About screen, terminology and accessibility. Use for any visible UI change.
---

# UI / UX

## Tasks
1. Add ⋮ in the TopAppBar: Model Hub, System Instructions, About. Move the instructions editor out of the drawer; keep the stored value.
2. Welcome dialog and About exactly as in the prompt, sections 7 and 8. Copy is fixed; do not rewrite it.
3. Apply the terminology table (prompt section 9) to every string; move strings to `strings.xml`.
4. Rename visible "AKHM" to "KHAN-AI" (label, titles, placeholders, share chooser, logs header). Keep package and storage names.
5. Thinking control: hidden when unsupported, switch when toggleable, disabled chip "Always On" otherwise.
6. Settings that need reload show "Reload to apply" with a button.
7. Every long action has loading, progress, cancel, empty, error and offline states.
8. New icon/branding only if the owner asks; keep the current launcher icon.

## Welcome logic
```
if (!prefs.getBoolean("onboarding_done", false)) {
    if (hasAnyMessage || hasAnyModel) markDone()   // upgrading user
    else showDialog()                              // mark done on Get Started
}
```
Check this off the main thread. Open Instagram with `ACTION_VIEW`; catch `ActivityNotFoundException`.

## Quality bar
48 dp touch targets, content descriptions, 200% font scale without clipping, light and dark, small screens, IME does not cover input, state survives rotation.

## Learn from
- https://github.com/a-ghorbani/pocketpal-ai (model management flows)
- https://github.com/google-ai-edge/gallery (download and model library UX)
