---
title: Per-app proxy
description: Choose how each app's traffic is routed.
---

Open **Routing → Apps** to choose a route for each app. Search by name from the toolbar. The menu can also show system apps and work-profile apps.

Apps are grouped by route in the same order as the route picker, with unchanged apps last. Each group has a heading and a solid divider. **Always proxied** apps share one group, including those using a specific server; their label is **Always proxied with ServerName**. Apps within each group are sorted alphabetically.

When the visible app list is non-empty, a row of filter chips above it displays app counts for **All**, **Proxied**, and **Not proxied**, and adds **Always proxied**, **Specific server**, **Bypass TUN**, and **Default outbound** when apps use those rootful routes. **Default server** appears when at least one app uses the default selected server alongside **Always proxied** or **Specific server** apps; while the list has apps, an active chip stays visible even if its count drops to zero. Selecting a chip filters the grouped list, search results, and recently installed apps; tapping an active chip again resets the filter to **All**.

Opening search shows up to five recently installed apps, newest first, respecting the system-app and work-profile filters. Typing switches smoothly to search results; rows animate as the query changes. Clearing the query returns to recently installed apps, and closing search restores the grouped list.

## Routes

| Route | Effect | Mode |
| --- | --- | --- |
| **Default selected server** | Uses the server selected on the home screen. This is the default. | Both |
| **Not proxied** | Uses the device network directly. With root and **Transparent proxy**, its DNS lookups still go to the [proxied domains resolver](/docs/guide/settings/#dns). | Both |
| **Default outbound** | Uses the default outbound chosen in Settings. | Rootful |
| **Specific server** | Sends the app through a server of your choice. Routing rules still apply. | Rootful |
| **Always proxied** | With a specific server: sends *all* of the app's traffic through it, ignoring routing rules. | Rootful |

In rootless mode, rootful-only routes are skipped, and the log says how many were.

## Bulk actions

The menu has **Bypass all apps**, which sets every app to *Not proxied*, and **Reset to defaults**.

**Import from clipboard** reads package names from the clipboard and opens a dialog to assign them to a route. It accepts plain lists separated by newlines, commas, semicolons or whitespace (such as Happ exports), as well as lists with an optional leading `true` or `false` bypass flag (such as v2rayNG exports). When proxying the listed apps in rootful mode, you can pick a specific server and **Always proxied**; the dialog also lets you choose whether unlisted apps switch to the opposite route or stay unchanged.

**Export to clipboard** copies either the proxied or the non-proxied package names, one per line.

## Provider-managed app routing

A subscription can [supply a per-app list](/docs/providers/per-app-routing/). While **Settings → Routing policy** is set to *Subscription provider* (the default), the selected subscription's list is applied automatically and the Apps tab shows who manages it.

If you edit a route, the app offers to **switch to manual mode**, which stops automatic updates. Your manual changes to apps the provider doesn't list survive refreshes.
