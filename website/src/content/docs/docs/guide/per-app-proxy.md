---
title: Per-app proxy
description: Choose how each app's traffic is routed.
---

Open **Routing → Apps** to choose a route for each app. Search by name from the toolbar. The menu can also show system apps and work-profile apps.

Apps are grouped by route in the same order as the route picker (**Proxy**, **Specific server**, **Direct**, **Block**), with unchanged **Default** apps last. Each group has a heading and a solid divider. Apps within each group are sorted alphabetically.

When the visible app list is non-empty, a row of filter chips above it displays app counts for **All**, **Proxy**, and **Direct**, and adds **Block**, **Default**, and **Specific server** when those routes are active or divide the list. While the list has apps, an active chip stays visible even if its count drops to zero. Selecting a chip filters the grouped list, search results, and recently installed apps; tapping an active chip again resets the filter to **All**.

Opening search shows up to five recently installed apps, newest first, respecting the system-app and work-profile filters. Typing switches smoothly to search results; rows animate as the query changes. Clearing the query returns to recently installed apps, and closing search restores the grouped list.

## Routes

The route picker uses the same modes as **Routing → Rules** and **Settings → Default outbound**, followed in rootful mode by a **Follow routing rules** toggle and a **Server** picker (**Default selected server** or any specific server). Changes are saved when you close the dialog.

| Mode | Follow routing rules | Server | Effect | Availability |
| --- | --- | --- | --- | --- |
| **Default (*proxy* / *direct* / *block*)** | Always on | **Default selected server** or a specific server (Rootful) | Follows routing rules and uses **Settings → Default outbound** (or the subscription provider's routing fallback) for unmatched traffic. Picking a specific server routes any *proxy* rules — and the fallback when the default outbound is *Proxy* — through that server. | Both (specific server: Rootful) |
| **Proxy** | Toggleable | **Default selected server** or a specific server | Uses the chosen proxy server for unmatched traffic regardless of **Settings → Default outbound**. Turning **Follow routing rules** off sends *all* of the app's traffic through that server, ignoring routing rules. | Rootful |
| **Direct** | Off | Disabled | Connects directly over the device network without using Xray or routing rules. With root and **Transparent proxy**, DNS lookups still go to the [proxied domains resolver](/docs/guide/settings/#dns). | Both |
| **Block** | Off | Disabled | Blocks all network access for the app at the kernel level. | Rootful |

In rootless mode, rootful-only routes fall back to the default outbound, and the log says how many did.

## Bulk actions

The menu has **Reset to defaults**, which returns every app to *Default*, and (in rootless mode) **Bypass all apps**, which sets every app to *Direct*.

**Import from clipboard** reads package names from the clipboard and opens a dialog to assign them to a route. It accepts plain lists separated by newlines, commas, semicolons or whitespace (such as Happ exports), as well as lists with an optional leading `true` or `false` bypass flag (such as v2rayNG exports). When proxying the listed apps in rootful mode, you can pick a specific server and toggle **Follow routing rules**; the dialog also lets you choose whether unlisted apps switch to the opposite route or stay unchanged.

**Export to clipboard** copies either the proxy or the direct package names, one per line.

## Provider-managed app routing

A subscription can [supply a per-app list](/docs/providers/per-app-routing/). While **Settings → Routing policy** is set to *Subscription provider* (the default), the selected subscription's list is applied automatically and the Apps tab shows who manages it.

If you edit a route, the app offers to **switch to manual mode**, which stops automatic updates. Your manual changes to apps the provider doesn't list survive refreshes.
