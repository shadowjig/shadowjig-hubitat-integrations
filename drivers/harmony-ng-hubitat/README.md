# Harmony-NG driver for Hubitat

With Logitech outages recently (~winter 2026) I switched my Harmony Remote and Hub to use this 3rd part firmware: https://github.com/Harmony-NG/harmony-ng
As such a Hubitat integration was missing, so I created this integration.  

This Hubitat parent driver connects to a Harmony-NG Hub (github link above) activities and creates a **Generic Component Switch** child for each activity. Turn a child on to start the activity. Turn the active child off, or turn the parent off, to power everything off. Turning an inactive child off will not stop the currently running activity. **Refresh** also updates the names and labels of existing activity children, including children whose labels were changed manually in Hubitat, without replacing their devices.

The driver connects to the Harmony-NG Hub's `/ws` WebSocket on port `8089` by default for instant activity updates (and automatically refreshes when `config_changed` arrives), with exponential-backoff reconnect and HTTP polling fallback if the socket disconnects or **Use WebSocket** is turned off. It authenticates using an `Authorization: Bearer` header when a token is configured — it does not put the token in the URL, and it does not connect to the handheld remote's USB Ethernet address or the stock Logitech WebSocket service.

The parent device also exposes **PushableButton** and **HoldableButton** with four buttons. Physical keys from the configured Harmony RF remote slot become Hubitat `pushed` or `held` events on the parent, so the parent can be selected directly in Button Controller and other button apps. Button events require the WebSocket connection; HTTP polling does not carry them.

## Install with Hubitat Package Manager
In HPM, Search for Harmony-NG from shadowjig in Hubitat Package Manager and install it.

## Configure the driver

1. Under **Devices**, add a new **Virtual Device** with type **Harmony-NG Hub Parent**.
2. Open the preferences for the new device, enter the IP address of the Harmony-NG hub, the number (defaults to 8089), and, if authentication is enabled, a personal access token. A token with `user` role is sufficient for activity control.
3. Save preferences.
4. Select a **default activity** and save preferences again if you want the parent device's On command to start an activity. Child switches work without a default activity.
5. Click **Refresh** and check that the activity child switches appear. Turn one on, then confirm the Harmony-NG Hub starts the activity. Use the child devices in Rule Machine, Button Controller, or Hubitat Dashboard.

### Map physical keys from an RF remote

1. Set **Remote slot** to the slot where your Harmony-NG RF remote is paired (default `1`) and leave **Use WebSocket** enabled. This works with any paired RF remote model; the keys do not have to be Home Control keys.
2. Wait for the parent's **wsStatus** attribute to show `connected`. Run **learnRemoteButton** on the parent, select Hubitat button `1`, then press the physical key you want to assign within 30 seconds. The **buttonLearningStatus** attribute reports the result.
3. Repeat for buttons `2`, `3`, and `4` as desired. **cancelRemoteButtonLearning** ends a pending capture. A key already mapped to another button is rejected and the driver keeps waiting until the timeout; a timeout leaves the existing mapping unchanged. The captured press is consumed and does not trigger a Hubitat automation.

You can also enter or edit the exact case-sensitive Harmony-NG `button` identifiers in the four **RF remote key for Hubitat button 1–4** preferences. To discover them manually, enable debug logging and press each key; the parent log shows `RF remote slot ... button '...' action '...'`. Leave a field blank to disable that Hubitat button. The same identifier in more than one field is ambiguous and is ignored.

Only `button` WebSocket events with `source: "remote_rf"` from that slot are eligible. On `press` or `tap`, `pressType: "short"` emits `pushed` and `pressType: "long"` emits `held`; if `pressType` is absent, the event remains a `pushed`. `pressType: "double"` and unknown types are ignored. `hold` and `release` actions never emit additional button events. Harmony-NG provides `pressType` when a key has a long- or double-press binding; without it, this driver cannot reliably distinguish a long hold. API client and Bluetooth remote events are ignored; Bluetooth remote events have no RF slot and need separate source selection to support safely. The manual Hubitat `push` and `hold` commands emit digital events.

## Manual installation

1. In Hubitat, open **Drivers Code** and choose **New Driver**. Paste the
   contents of `harmony-ng-hub-parent.groovy`, then save.
2. Follow **Configure the driver** above.

You can also call these commands on the parent device (all over Harmony-NG's native port `8089` API — no Logitech-compatible port `8088` needed):

- **Activities:** `startActivity(activityId)`, `stopActivity()`, `getCurrentActivity()`
- **Activity keys** (uses the configured **Remote slot**, default `1`): `pressActivityKey(button, action)`, plus shortcuts `volumeUp()`, `volumeDown()`, `mute()` (`VolumeMute`), `channelUp()`, `channelDown()`, `previousChannel()` (`PrevChannel`), `play()`, `pause()`, `stop()`
- **Favorites:** `favorite(label)` (runs the running activity's favorite on the configured slot)
- **Device commands:** `sendCommand(deviceId, command)` (via `POST /api/ir-send`)

## Existing Logitech Harmony parent device

The driver uses the same `<parent device ID>-<activity ID>` child identifiers as Dan Ogorchock's Logitech Harmony parent driver. If you change an existing parent device's type to **Harmony-NG Hub Parent**, its existing activity child devices can remain associated with the parent. Update the Hub IP, token and default activity, then click Refresh. The old **PowerOff** child (if present) still powers off when turned on. Back up the Hubitat hub before changing the type of an existing device; creating a fresh parent is simpler when preserving existing automation device references is unnecessary.

The driver does not delete activity children when an activity disappears from Harmony-NG. This preserves Rule Machine and dashboard references; remove stale children manually if needed.

## Troubleshooting

- If no children appear, check **Logs** for the parent. Verify that Hubitat can reach `http://<HARMONY_NG_HUB_IP>:8089/api/activities` on your LAN.
- A `401 Unauthorized` response means you need a valid Harmony-NG personal access token in the device preferences. The token is sent in a bearer header.
- The **presence** attribute shows `not present` when a status request fails. The last known activity switches are retained while the Hub is unreachable.

## License and attribution

This driver is based in part on
[Dan Ogorchock's Logitech Harmony Hub Parent](https://github.com/ogiewon/Hubitat/tree/master/Drivers/logitech-harmony-hub-parent.src)
(Copyright 2018-2022 Dan G Ogorchock), licensed under Apache License 2.0.
The Harmony-NG adaptation in 2026 replaced the Logitech XMPP connection with
Harmony-NG's HTTP API and adapted activity discovery, status polling, and
child naming. The Harmony-NG endpoints are documented in
[Harmony-NG's API reference](https://github.com/Harmony-NG/harmony-ng/blob/main/docs/API.md).

Distribute `harmony-ng-hub-parent.groovy` with `LICENSE` and `NOTICE`. Keep
the source header and the notices identifying the original and the changes
when distributing modified versions.

## Publishing updates

The files in this directory are the HPM package. Keep their paths on the `main` branch stable, particularly the raw driver and manifest URLs. The
repository catalog is at the repository root in `repository.json`. For each release, update `version`, `dateReleased`, and `releaseNotes` in `packageManifest.json`, then test HPM's **Update** and **Repair** actions.
Keep the driver's HPM UUID stable across releases. The `LICENSE`, `NOTICE`,
and copyright header should accompany the driver in every distribution.
