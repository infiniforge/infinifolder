# InfiniFolder UX critique

## Overall assessment

InfiniFolder has a strong functional foundation: browsing, storage connections, selection, transfers, recovery, and windowed browsing all fit a coherent file manager. The main UX issue is that too much of that capability is exposed at the same level. The interface reads more like a powerful utility assembled over time than a finished product with a clear first path for everyday tasks.

This is a source-level audit, so it assesses structure and interaction patterns, not actual on-device spacing, visual balance, or contrast.

## Highest-priority changes

1. **Give the main screen a clearer navigation structure.** The root combines local storage, saved connections, links, pins, app storage, downloads, and recent links. Group these into a few named sections such as *On this device*, *Network and cloud*, *Pinned*, and *Recent*. Make an empty or first-run state explain how to add a location.

2. **Reduce toolbar crowding and make actions readable.** The toolbar puts menu, pane switch, create, link, refresh, search, layout, floating window, and debug controls together in a horizontally scrolling strip. Several depend on symbols or emoji, and some controls have a minimum width of only 40 dp. On phones, users may not realize more actions are offscreen. Use a standard top app bar with the current location title, a small set of primary actions, and a clearly labeled overflow menu. Use consistent vector icons and keep every touch target at least 48 dp.

3. **Make common file actions visible without requiring a long press.** Long press is useful for power users, but it hides important actions from newcomers and is less discoverable for accessibility users. Keep it, while adding a visible overflow affordance on file rows or cards. When items are selected, show a clear selection bar with the item count and the main available actions.

4. **Simplify the menu hierarchy.** The custom menu has nested categories and a back-to-parent header; the breadth of actions makes it easy to lose track of where an item lives. Separate everyday actions from advanced tools. Put location and navigation actions in the navigation surface, file actions in selection and context controls, and settings in a conventional settings area. Explain unavailable actions when useful instead of presenting long runs of disabled options.

5. **Turn settings into coherent screens rather than a collection of dialogs.** Give themes, icon behavior, viewer defaults, and floating or embedded appearance their own pages with short summaries under each option, so users can understand the effect before opening a dialog. Keep advanced registries and specialized settings out of the primary settings path.

## Finish and polish

- **Standardize terminology.** “Virtual root,” “container link,” “connection,” “location,” and “storage source” can sound like different concepts. Use one everyday term in the UI, with technical details available in properties.
- **Make navigation state more legible.** Consistently show the current location, parent path, and whether the user is in a folder, archive, search result, or special area.
- **Use consistent confirmations and feedback.** For destructive work, show the target and consequences plainly; after successful reversible actions, offer Undo where the operation model supports it.
- **Review screen-reader and large-text behavior.** Check custom menus, toolbar, badges, and file cards. Some controls set useful descriptions, but each toolbar control needs a meaningful state-aware accessibility label.

I would start with root organization, the toolbar, and visible file actions. Those changes would make the app substantially more approachable without removing its advanced storage tools.
