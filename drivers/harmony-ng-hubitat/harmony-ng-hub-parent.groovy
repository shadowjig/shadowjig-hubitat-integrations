/**
 * Harmony-NG Hub Parent for Hubitat Elevation
 *
 * Creates a Generic Component Switch for each Harmony-NG activity. The child
 * device IDs follow Dan Ogorchock's Logitech Harmony Hub Parent convention
 * (<parent device ID>-<activity ID>) so existing activity children can be
 * retained when changing an existing parent device to this driver.
 *
 * Based in part on Dan G Ogorchock's Logitech Harmony Hub Parent driver:
 * https://github.com/ogiewon/Hubitat/tree/master/Drivers/logitech-harmony-hub-parent.src
 * Copyright 2018-2022 Dan G Ogorchock
 * SPDX-License-Identifier: Apache-2.0
 *
 * Modified in 2026 for Harmony-NG: replaced the Logitech XMPP transport with
 * the Harmony-NG HTTP API and WebSocket (/ws) push events, adapted activity
 * discovery, status polling fallback, activity key / favorite / device command
 * controls, and activity child naming. See the accompanying LICENSE and NOTICE.
 */

import groovy.json.JsonSlurper
import groovy.transform.Field

@Field static final int WS_MIN_RECONNECT_SECONDS = 5
@Field static final int WS_MAX_RECONNECT_SECONDS = 60
@Field static final int BUTTON_LEARN_SECONDS = 30
@Field static final Set VALID_KEY_ACTIONS = ["tap", "press", "hold", "release"] as Set

metadata {
    definition(name: "Harmony-NG Hub Parent", namespace: "shadowjig", author: "shadowjig") {
        capability "Actuator"
        capability "HoldableButton"
        capability "Initialize"
        capability "Presence Sensor"
        capability "PushableButton"
        capability "Refresh"
        capability "Switch"

        attribute "currentActivity", "string"
        attribute "currentActivityId", "string"
        attribute "activityState", "string"
        attribute "wsStatus", "string"
        attribute "buttonLearningStatus", "string"

        command "startActivity", [[name: "Activity ID", type: "STRING", description: "Harmony-NG activity ID"]]
        command "stopActivity"
        command "getCurrentActivity"
        command "pressActivityKey", [
            [name: "Button", type: "STRING", description: "Harmony-NG key name (e.g. VolumeUp, VolumeMute, Play)"],
            [name: "Action", type: "ENUM", constraints: ["tap", "press", "hold", "release"], description: "Key action (default: tap)"]
        ]
        command "sendCommand", [
            [name: "Device ID", type: "STRING", description: "Harmony-NG device ID or name"],
            [name: "Command", type: "STRING", description: "Command name on the device"]
        ]
        command "favorite", [[name: "Label", type: "STRING", description: "Favorite button label in the running activity"]]
        command "learnRemoteButton", [[name: "Hubitat button number*", type: "ENUM", constraints: ["1", "2", "3", "4"], description: "Press the desired physical key on the configured RF remote within 30 seconds"]]
        command "cancelRemoteButtonLearning"
        command "volumeUp"
        command "volumeDown"
        command "mute"
        command "channelUp"
        command "channelDown"
        command "previousChannel"
        command "play"
        command "pause"
        command "stop"
    }

    preferences {
        input name: "hubIp", type: "text", title: "Harmony-NG Hub LAN IP or hostname", required: true
        input name: "hubPort", type: "text", title: "Harmony-NG HTTP port", defaultValue: "8089", required: true
        input name: "accessToken", type: "password", title: "Personal access token (leave blank if authentication is off)", required: false
        input name: "defaultActivity", type: "enum", title: "Activity started by turning on the parent switch", options: activityOptions(), required: false
        input name: "remoteSlot", type: "enum", title: "Remote slot for activity keys, favorites, and physical buttons", options: ["1": "Slot 1", "2": "Slot 2", "3": "Slot 3", "4": "Slot 4", "5": "Slot 5", "6": "Slot 6"], defaultValue: "1", required: true
        input name: "remoteButton1", type: "text", title: "RF remote key for Hubitat button 1", description: "Use learnRemoteButton or enter the exact case-sensitive Harmony-NG button identifier. Blank disables it.", required: false
        input name: "remoteButton2", type: "text", title: "RF remote key for Hubitat button 2", description: "Exact Harmony-NG button identifier (case-sensitive); leave blank to disable.", required: false
        input name: "remoteButton3", type: "text", title: "RF remote key for Hubitat button 3", description: "Exact Harmony-NG button identifier (case-sensitive); leave blank to disable.", required: false
        input name: "remoteButton4", type: "text", title: "RF remote key for Hubitat button 4", description: "Exact Harmony-NG button identifier (case-sensitive); leave blank to disable.", required: false
        input name: "useWebSocket", type: "bool", title: "Use WebSocket (/ws) for instant updates (falls back to polling)", defaultValue: true
        input name: "pollSeconds", type: "enum", title: "Status check / keepalive interval", options: ["30": "30 seconds", "60": "1 minute", "120": "2 minutes", "300": "5 minutes"], defaultValue: "30"
        input name: "debugLogging", type: "bool", title: "Enable debug logging", defaultValue: false
    }
}

void installed() {
    advertiseButtons()
    sendEvent(name: "buttonLearningStatus", value: "idle")
    sendEvent(name: "presence", value: "not present")
    sendEvent(name: "switch", value: "off")
    sendEvent(name: "wsStatus", value: "disconnected")
    updated()
}

void deviceTypeUpdated() {
    updated()
}

void initialize() {
    updated()
}

void updated() {
    unschedule()
    if (state.buttonLearningNumber != null) {
        stopRemoteButtonLearning()
        publishIfChanged(device, "buttonLearningStatus", "idle")
    }
    if (device.currentValue("buttonLearningStatus") == null) {
        sendEvent(name: "buttonLearningStatus", value: "idle")
    }
    disconnectWebSocket()
    advertiseButtons()
    validateButtonMappings()
    if (!hubIp?.toString()?.trim()) {
        log.warn "${device.displayName}: enter the Harmony-NG Hub LAN IP and save preferences"
        return
    }
    try {
        parsedHubPort()
    } catch (IllegalArgumentException e) {
        log.warn "${device.displayName}: ${e.message}"
        return
    }
    refresh()
    if (isWebSocketEnabled()) {
        state.wsReconnectDelay = WS_MIN_RECONNECT_SECONDS
        connectWebSocket()
    } else {
        publishIfChanged(device, "wsStatus", "disabled")
    }
    schedulePoll()
}

void uninstalled() {
    unschedule()
    disconnectWebSocket()
}

private void schedulePoll() {
    int seconds = (pollSeconds ?: "30").toString().toInteger()
    runIn(seconds, "poll", [overwrite: true])
}

void poll() {
    try {
        if (isWebSocketEnabled() && isWebSocketConnected()) {
            sendWsMessage([action: "ping", msgId: nextMsgId()])
        } else {
            refreshStatus()
        }
    } finally {
        schedulePoll()
    }
}

void refresh() {
    Map data = readJson("/api/activities")
    if (data == null) return
    if (!(data.activities instanceof List)) {
        log.warn "${device.displayName}: /api/activities did not return an activities list"
        markUnavailable()
        return
    }

    Map names = [:]
    data.activities.each { activity ->
        String id = activity?.id?.toString()
        if (id && id != "-1") {
            names[id] = activity?.name?.toString() ?: "Activity ${id}"
            createActivityChild(id, names[id])
        }
    }
    state.activityNames = names

    // The list endpoint includes the same state as /api/current_activity.
    if (data.containsKey("currentId") && data.containsKey("state")) {
        applyStatus(data.currentId?.toString(), data.state, data.queued)
    } else {
        refreshStatus()
    }
}

void getCurrentActivity() {
    refreshStatus()
}

boolean refreshStatus() {
    Map data = readJson("/api/current_activity")
    if (data == null) return false
    if (!data.containsKey("activity") && !data.containsKey("currentId")) {
        log.warn "${device.displayName}: /api/current_activity did not return an activity ID"
        markUnavailable()
        return false
    }
    return applyStatus((data.activity ?: data.currentId)?.toString(), data.state, data.queued)
}

private boolean applyStatus(String activityId, Object rawState, Object queued) {
    String id = activityId ?: "-1"
    int status
    try {
        status = rawState.toString().toInteger()
    } catch (Exception ignored) {
        log.warn "${device.displayName}: unknown activity state from Harmony-NG"
        markUnavailable()
        return false
    }
    if (status < 0 || status > 3) {
        log.warn "${device.displayName}: unsupported activity state ${status}"
        markUnavailable()
        return false
    }
    String statusName = ["idle", "starting", "running", "stopping"].getAt(status)

    boolean active = (id != "-1" && (status == 1 || status == 2))
    String name = active ? ((state.activityNames ?: [:])[id] ?: "Activity ${id}") : "Off"
    publishIfChanged(device, "presence", "present")
    publishIfChanged(device, "currentActivityId", active ? id : "-1")
    publishIfChanged(device, "currentActivity", name)
    publishIfChanged(device, "activityState", statusName)
    publishIfChanged(device, "switch", active ? "on" : "off")

    childDevices.each { child ->
        String childId = childActivityId(child)
        if (childId != null) {
            String value = childId == "-1" ? (active ? "off" : "on") : ((active && childId == id) ? "on" : "off")
            publishIfChanged(child, "switch", value)
        }
    }

    if (debugLogging) log.debug "${device.displayName}: activity=${id}, state=${statusName}, queued=${queued}"
    if (!isWebSocketConnected() && (status == 1 || status == 3 || (queued != null && queued.toString() != "-1"))) {
        runIn(5, "refreshStatus", [overwrite: true])
    }
    return true
}

void connectWebSocket() {
    if (!isWebSocketEnabled()) {
        publishIfChanged(device, "wsStatus", "disabled")
        return
    }
    if (!hubIp?.toString()?.trim()) return
    try {
        parsedHubPort()
    } catch (IllegalArgumentException e) {
        log.warn "${device.displayName}: ${e.message}"
        return
    }
    state.wsClosing = false
    String url = wsUrl()
    if (debugLogging) log.debug "${device.displayName}: connecting WebSocket ${url}"
    try {
        Map opts = [pingInterval: 30]
        Map hdrs = authHeaders()
        if (hdrs) opts.headers = hdrs
        interfaces.webSocket.connect(opts, url)
    } catch (Exception e) {
        log.warn "${device.displayName}: WebSocket connect failed: ${e.message}"
        publishIfChanged(device, "wsStatus", "disconnected")
        scheduleWsReconnect()
    }
}

private void disconnectWebSocket() {
    state.wsClosing = true
    state.wsConnected = false
    unschedule("connectWebSocket")
    try {
        interfaces.webSocket.close()
    } catch (Exception ignored) {
        // Socket may not be open yet.
    }
    publishIfChanged(device, "wsStatus", isWebSocketEnabled() ? "disconnected" : "disabled")
}

void webSocketStatus(String status) {
    if (debugLogging) log.debug "${device.displayName}: WebSocket status: ${status}"
    if (status?.startsWith("status: open")) {
        state.wsConnected = true
        state.wsClosing = false
        state.wsReconnectDelay = WS_MIN_RECONNECT_SECONDS
        unschedule("connectWebSocket")
        publishIfChanged(device, "wsStatus", "connected")
        publishIfChanged(device, "presence", "present")
        return
    }
    if (status?.startsWith("status: closing") || status?.startsWith("failure:")) {
        boolean intentional = (state.wsClosing == true)
        state.wsConnected = false
        publishIfChanged(device, "wsStatus", isWebSocketEnabled() ? "disconnected" : "disabled")
        if (status.startsWith("failure:")) {
            log.warn "${device.displayName}: WebSocket error: ${status}"
        }
        if (!intentional && isWebSocketEnabled()) {
            scheduleWsReconnect()
        }
    }
}

private void scheduleWsReconnect() {
    if (!isWebSocketEnabled()) return
    int delay = (state.wsReconnectDelay ?: WS_MIN_RECONNECT_SECONDS) as int
    delay = Math.min(Math.max(delay, WS_MIN_RECONNECT_SECONDS), WS_MAX_RECONNECT_SECONDS)
    state.wsReconnectDelay = Math.min(delay * 2, WS_MAX_RECONNECT_SECONDS)
    if (debugLogging) log.debug "${device.displayName}: reconnecting WebSocket in ${delay}s"
    runIn(delay, "connectWebSocket", [overwrite: true])
}

void parse(String message) {
    if (!message) return
    Object parsed
    try {
        parsed = new JsonSlurper().parseText(message)
    } catch (Exception e) {
        if (debugLogging) log.debug "${device.displayName}: ignored non-JSON WebSocket message: ${e.message}"
        return
    }
    if (!(parsed instanceof Map)) return
    Map msg = parsed as Map
    String type = msg.type?.toString()
    switch (type) {
        case "snapshot":
            if (msg.activity_state instanceof Map) {
                Map st = msg.activity_state as Map
                applyStatus(st.activity?.toString(), st.state, st.queued)
            }
            break
        case "activity_state":
            applyStatus(msg.activity?.toString(), msg.state, msg.queued)
            break
        case "button":
            handleRemoteButton(msg)
            break
        case "config_changed":
            if (debugLogging) log.debug "${device.displayName}: config_changed received, scheduling refresh"
            runIn(2, "refresh", [overwrite: true])
            break
        case "pong":
            publishIfChanged(device, "presence", "present")
            if (debugLogging) log.debug "${device.displayName}: pong (activity=${msg.activity}, state=${msg.state})"
            break
        case "ack":
            if (msg.ok == false) {
                log.warn "${device.displayName}: WebSocket ${msg.action} failed (${msg.code}): ${msg.error}"
            } else if (debugLogging) {
                log.debug "${device.displayName}: WebSocket ${msg.action} ack ok"
            }
            break
        default:
            if (debugLogging) log.debug "${device.displayName}: ignored WebSocket message type '${type}'"
            break
    }
}

private void advertiseButtons() {
    if (device.currentValue("numberOfButtons")?.toString() != "4") {
        sendEvent(name: "numberOfButtons", value: 4)
    }
}

private void validateButtonMappings() {
    Map<String, Integer> seen = [:]
    (1..4).each { int number ->
        String key = buttonMapping(number)
        if (key) {
            if (seen.containsKey(key)) {
                log.warn "${device.displayName}: Harmony-NG button '${key}' is assigned to Hubitat buttons ${seen[key]} and ${number}; ambiguous presses will be ignored"
            } else {
                seen[key] = number
            }
        }
    }
}

private String buttonMapping(int number) {
    return settings["remoteButton${number}"]?.toString()?.trim()
}

void learnRemoteButton(String buttonNumber) {
    String selected = buttonNumber?.trim()
    if (!(selected in ["1", "2", "3", "4"])) {
        log.warn "${device.displayName}: select a Hubitat button number from 1 to 4"
        return
    }
    if (!isWebSocketConnected()) {
        stopRemoteButtonLearning()
        log.warn "${device.displayName}: connect the Harmony-NG WebSocket before learning a button"
        publishIfChanged(device, "buttonLearningStatus", "WebSocket disconnected")
        return
    }

    int number = selected.toInteger()
    state.buttonLearningNumber = number
    state.buttonLearningExpiresAt = now() + BUTTON_LEARN_SECONDS * 1000L
    runIn(BUTTON_LEARN_SECONDS, "expireRemoteButtonLearning", [overwrite: true])
    publishIfChanged(device, "buttonLearningStatus", "waiting for button ${number} on slot ${parsedRemoteSlot()}")
    log.info "${device.displayName}: press the desired key on RF remote slot ${parsedRemoteSlot()} for Hubitat button ${number} within ${BUTTON_LEARN_SECONDS} seconds"
}

void cancelRemoteButtonLearning() {
    stopRemoteButtonLearning()
    publishIfChanged(device, "buttonLearningStatus", "idle")
    log.info "${device.displayName}: RF remote button learning cancelled"
}

void expireRemoteButtonLearning() {
    if (state.buttonLearningNumber == null) return
    long remainingMs = ((state.buttonLearningExpiresAt ?: 0L) as long) - now()
    if (remainingMs > 0L) {
        int remainingSeconds = Math.max(1, ((remainingMs + 999L) / 1000L) as int)
        runIn(remainingSeconds, "expireRemoteButtonLearning", [overwrite: true])
        return
    }
    int number = state.buttonLearningNumber as int
    stopRemoteButtonLearning()
    publishIfChanged(device, "buttonLearningStatus", "timed out")
    log.warn "${device.displayName}: learning Hubitat button ${number} timed out; mapping unchanged"
}

private void stopRemoteButtonLearning() {
    state.buttonLearningNumber = null
    state.buttonLearningExpiresAt = null
    unschedule("expireRemoteButtonLearning")
}

private void captureRemoteButton(int number, String button) {
    boolean duplicate = (1..4).any { int other ->
        other != number && buttonMapping(other) == button
    }
    if (duplicate) {
        log.warn "${device.displayName}: '${button}' is already mapped to another Hubitat button; still waiting for button ${number}"
        return
    }

    stopRemoteButtonLearning()
    try {
        device.updateSetting("remoteButton${number}", [value: button, type: "text"])
        publishIfChanged(device, "buttonLearningStatus", "mapped button ${number}: ${button}")
        log.info "${device.displayName}: mapped Hubitat button ${number} to RF remote key '${button}'"
    } catch (Exception e) {
        publishIfChanged(device, "buttonLearningStatus", "save failed for button ${number}")
        log.warn "${device.displayName}: could not save RF remote key for Hubitat button ${number}: ${e.message}"
    }
}

private void handleRemoteButton(Map msg) {
    if (msg.source != "remote_rf") return

    String button = (msg.button instanceof String) ? msg.button : null
    String action = (msg.action instanceof String) ? msg.action : null
    if (debugLogging) log.debug "${device.displayName}: RF remote slot ${msg.slot} button '${button}' action '${action}'"
    if (!(msg.slot instanceof Number) || msg.slot != parsedRemoteSlot()) return
    // A key with a long/double-press binding may arrive as a single tap.
    if (!button || !(action in ["press", "tap"])) return

    if (state.buttonLearningNumber != null) {
        if (now() >= ((state.buttonLearningExpiresAt ?: 0L) as long)) {
            expireRemoteButtonLearning()
        } else {
            captureRemoteButton(state.buttonLearningNumber as int, button)
            return
        }
    }

    List<Integer> matches = []
    (1..4).each { int number ->
        if (buttonMapping(number) == button) matches << number
    }
    if (matches.size() != 1) return

    String eventName
    if (!msg.containsKey("pressType")) {
        eventName = "pushed"
    } else if (msg.pressType == "short") {
        eventName = "pushed"
    } else if (msg.pressType == "long") {
        eventName = "held"
    } else {
        // A double press or unknown type is neither a short push nor a long hold.
        return
    }
    sendEvent(name: eventName, value: matches[0], isStateChange: true, type: "physical")
}

void push(Integer buttonNumber) {
    if (buttonNumber == null || buttonNumber < 1 || buttonNumber > 4) {
        log.warn "${device.displayName}: push requires a Hubitat button number from 1 to 4"
        return
    }
    sendEvent(name: "pushed", value: buttonNumber, isStateChange: true, type: "digital")
}

void hold(Integer buttonNumber) {
    if (buttonNumber == null || buttonNumber < 1 || buttonNumber > 4) {
        log.warn "${device.displayName}: hold requires a Hubitat button number from 1 to 4"
        return
    }
    sendEvent(name: "held", value: buttonNumber, isStateChange: true, type: "digital")
}

private void sendWsMessage(Map payload) {
    try {
        interfaces.webSocket.sendMessage(groovy.json.JsonOutput.toJson(payload))
    } catch (Exception e) {
        if (debugLogging) log.debug "${device.displayName}: WebSocket send failed: ${e.message}"
        state.wsConnected = false
        publishIfChanged(device, "wsStatus", isWebSocketEnabled() ? "disconnected" : "disabled")
        scheduleWsReconnect()
        refreshStatus()
    }
}

private int nextMsgId() {
    int id = ((state.wsMsgId ?: 0) as int) + 1
    if (id > 1000000) id = 1
    state.wsMsgId = id
    return id
}

private boolean isWebSocketEnabled() {
    return (useWebSocket == null) ? true : (useWebSocket as boolean)
}

private boolean isWebSocketConnected() {
    return isWebSocketEnabled() && (state.wsConnected == true)
}

private void publishIfChanged(Object target, String attribute, String value) {
    if (target.currentValue(attribute)?.toString() != value) {
        target.sendEvent(name: attribute, value: value)
    }
}

private void createActivityChild(String id, String name) {
    String dni = "${device.id}-${id}"
    String childName = "${device.displayName}-${name}"
    Object child = getChildDevice(dni)
    try {
        if (child != null) {
            if (child.name != childName) child.setName(childName)
            if (child.label != name) child.setLabel(name)
            return
        }
        addChildDevice("hubitat", "Generic Component Switch", dni,
            [label: name, name: childName, isComponent: false])
        log.info "${device.displayName}: created activity switch '${name}' (${id})"
    } catch (Exception e) {
        log.warn "${device.displayName}: could not create or rename activity switch '${name}': ${e.message}"
    }
}

private Map activityOptions() {
    return (state?.activityNames instanceof Map) ? state.activityNames : [:]
}

private String childActivityId(Object child) {
    String prefix = "${device.id}-"
    String dni = child?.deviceNetworkId?.toString()
    return dni?.startsWith(prefix) ? dni.substring(prefix.length()) : null
}

void on() {
    if (!defaultActivity?.toString()) {
        log.warn "${device.displayName}: select a default activity to use the parent On command"
        return
    }
    startActivity(defaultActivity.toString())
}

void off() {
    stopActivity()
}

void startActivity(String activityId) {
    String id = activityId?.trim()
    if (!id) {
        log.warn "${device.displayName}: activity ID is required"
        return
    }
    if (id == "-1") {
        stopActivity()
        return
    }
    sendActivityCommand("/api/activity-start", [id: id])
}

void stopActivity() {
    sendActivityCommand("/api/activity-stop", [:])
}

void volumeUp() {
    pressActivityKey("VolumeUp")
}

void volumeDown() {
    pressActivityKey("VolumeDown")
}

void mute() {
    pressActivityKey("VolumeMute")
}

void channelUp() {
    pressActivityKey("ChannelUp")
}

void channelDown() {
    pressActivityKey("ChannelDown")
}

void previousChannel() {
    pressActivityKey("PrevChannel")
}

void play() {
    pressActivityKey("Play")
}

void pause() {
    pressActivityKey("Pause")
}

void stop() {
    pressActivityKey("Stop")
}

void pressActivityKey(String button, String action = "tap") {
    String key = button?.trim()
    if (!key) {
        log.warn "${device.displayName}: button name is required"
        return
    }
    String act = action?.trim()?.toLowerCase() ?: "tap"
    if (!VALID_KEY_ACTIONS.contains(act)) {
        log.warn "${device.displayName}: unsupported key action '${action}' (use tap, press, hold, or release)"
        return
    }
    sendHubPost("/api/activity-key", [slot: parsedRemoteSlot(), button: key, action: act])
}

void favorite(String label) {
    String fav = label?.trim()
    if (!fav) {
        log.warn "${device.displayName}: favorite label is required"
        return
    }
    sendHubPost("/api/favorite", [slot: parsedRemoteSlot(), label: fav])
}

void sendCommand(String deviceId, String command) {
    String dev = deviceId?.trim()
    String cmd = command?.trim()
    if (!dev || !cmd) {
        log.warn "${device.displayName}: device ID and command name are required"
        return
    }
    sendHubPost("/api/ir-send", [deviceId: dev, command: cmd, action: "tap"])
}

void componentOn(Object child) {
    String id = childActivityId(child)
    if (id == "-1") stopActivity()
    else if (id != null) startActivity(id)
}

void componentOff(Object child) {
    String id = childActivityId(child)
    if (id == null || id == "-1") return
    // Turning off an inactive child must never stop a different activity.
    // Check the Hub now: the cached state may lag a change made on the remote.
    if (refreshStatus() && device.currentValue("currentActivityId")?.toString() == id) {
        stopActivity()
    } else {
        publishIfChanged(child, "switch", "off")
    }
}

void componentRefresh(Object child) {
    refresh()
}

private void sendActivityCommand(String path, Map body) {
    if (sendHubPost(path, body) && !isWebSocketConnected()) {
        runIn(2, "refreshStatus", [overwrite: true])
    }
}

private boolean sendHubPost(String path, Map body) {
    if (!hubIp?.toString()?.trim()) {
        log.warn "${device.displayName}: configure the Harmony-NG Hub LAN IP first"
        return false
    }
    try {
        httpPostJson([uri: baseUrl() + path, headers: authHeaders(), body: body, timeout: 10]) { response ->
            if (response.data?.success != true && response.data?.ok != true) {
                String reason = response.data?.error ?: "HTTP ${response.status}"
                throw new IllegalStateException("Harmony-NG refused ${path} (${reason})")
            }
            if (debugLogging) log.debug "${device.displayName}: ${path} accepted"
        }
        return true
    } catch (Exception e) {
        log.warn "${device.displayName}: ${path} failed: ${e.message}"
        return false
    }
}

private Map readJson(String path) {
    if (!hubIp?.toString()?.trim()) return null
    try {
        Map result = null
        httpGet([uri: baseUrl() + path, headers: authHeaders(), contentType: "application/json", timeout: 10]) { response ->
            result = response.data as Map
        }
        if (!(result instanceof Map)) throw new IllegalStateException("Unexpected JSON response")
        publishIfChanged(device, "presence", "present")
        return result
    } catch (Exception e) {
        log.warn "${device.displayName}: ${path} failed: ${e.message}"
        markUnavailable()
        return null
    }
}

private Map authHeaders() {
    String token = accessToken?.toString()?.trim()
    return token ? [Authorization: "Bearer ${token}"] : [:]
}

private String baseUrl() {
    return "http://${hubIp.toString().trim()}:${parsedHubPort()}"
}

private String wsUrl() {
    return "ws://${hubIp.toString().trim()}:${parsedHubPort()}/ws"
}

private int parsedRemoteSlot() {
    try {
        int slot = (remoteSlot ?: "1").toString().toInteger()
        if (slot >= 1 && slot <= 6) return slot
    } catch (Exception ignored) {
    }
    return 1
}

private int parsedHubPort() {
    String value = hubPort?.toString()?.trim() ?: "8089"
    // Existing number preferences may have been displayed as e.g. "8,089".
    if (!value.matches(/[0-9]{1,5}|[0-9]{1,3}(,[0-9]{3})+/)) {
        throw new IllegalArgumentException("Harmony-NG HTTP port must be a number from 1 to 65535")
    }
    int port = value.replace(",", "").toInteger()
    if (port < 1 || port > 65535) {
        throw new IllegalArgumentException("Harmony-NG HTTP port must be a number from 1 to 65535")
    }
    return port
}

private void markUnavailable() {
    publishIfChanged(device, "presence", "not present")
}
