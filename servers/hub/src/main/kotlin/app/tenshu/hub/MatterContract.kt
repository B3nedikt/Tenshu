package app.tenshu.hub

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState
import org.tenshu.home.device.HomeDevice

/**
 * The matter.js server's WebSocket contract (`home-device-matter.md` MT-D1,
 * MT-D3) as **pure functions**: what a node dump means, which endpoints are
 * devices, how clusters map to capabilities and state, and how our verbs map
 * to cluster commands. [MatterBridge] is the I/O half; everything decidable
 * without a server lives here so payloads recorded from a real controller can
 * be replayed in unit tests.
 *
 * The contract we rely on (matter-server 1.6, schema 11–15):
 *
 *  - on connect the server sends one **server info** object (no `message_id`);
 *  - `start_listening` answers with the full node list and subscribes this
 *    connection to events;
 *  - a node is `{node_id, available, attributes: {"<endpoint>/<cluster>/<attribute>": value}}`;
 *  - `attribute_updated` carries `[node_id, "<endpoint>/<cluster>/<attribute>", value]`;
 *    `node_added` / `node_updated` carry a whole node; `node_removed` a node id;
 *  - `device_command {node_id, endpoint_id, cluster_id, command_name, payload}`
 *    answers `result` or `error_code` + `details`.
 *
 * ⚠ **Identity.** A row is one *application endpoint*:
 * `"matter:<hub>:<nodeId>:<endpointId>"`. The node id is minted by the
 * controller when the device is commissioned, so a device that is
 * factory-reset and commissioned again is a new row.
 *
 * ⚠ **Everything a device reports is untrusted** (T-HD-04; the source is the
 * home network): vendor, product and label strings pass through
 * [BridgeText.sanitise] before they leave this file.
 */
object Matter {

    /** What the id of everything this bridge reports starts with. */
    const val BRIDGE_ID = HomeDevice.BRIDGE_MATTER

    /** The Level Control scale's top; 0 is not a level a light reports. */
    const val MAX_LEVEL = 254

    /** Hard cap on rows one controller may produce, whatever the network announces. */
    const val MAX_DEVICES = 512

    /** Hard cap on attributes kept per node (a light has a few hundred). */
    const val MAX_ATTRIBUTES_PER_NODE = 4096

    const val CLUSTER_ON_OFF = 6
    const val CLUSTER_LEVEL_CONTROL = 8
    const val CLUSTER_DESCRIPTOR = 29
    const val CLUSTER_BASIC_INFORMATION = 40
    const val CLUSTER_POWER_SOURCE = 47
    const val CLUSTER_BRIDGED_DEVICE_BASIC_INFORMATION = 57
    const val CLUSTER_COLOR_CONTROL = 768
    const val CLUSTER_TEMPERATURE_MEASUREMENT = 1026
    const val CLUSTER_RELATIVE_HUMIDITY_MEASUREMENT = 1029

    /** Global attribute: a cluster's feature bitmap. */
    private const val ATTR_FEATURE_MAP = 65532

    /** Color Control feature bit: colour temperature. */
    private const val FEATURE_COLOR_TEMPERATURE = 0x10

    /** Color Control feature bit: a colour as hue and saturation. */
    private const val FEATURE_HUE_SATURATION = 0x1

    /** Color Control feature bit: a colour as CIE xy. */
    private const val FEATURE_XY = 0x8

    // Color Control attributes. Hue and saturation count to 254, x and y to 65536.
    private const val ATTR_CURRENT_HUE = 0
    private const val ATTR_CURRENT_SATURATION = 1
    private const val ATTR_CURRENT_X = 3
    private const val ATTR_CURRENT_Y = 4
    private const val ATTR_COLOR_TEMPERATURE_MIREDS = 7
    private const val ATTR_COLOR_MODE = 8
    private const val ATTR_ENHANCED_CURRENT_HUE = 16384
    private const val ATTR_ENHANCED_COLOR_MODE = 16385
    private const val ATTR_COLOR_TEMP_PHYSICAL_MIN_MIREDS = 16395
    private const val ATTR_COLOR_TEMP_PHYSICAL_MAX_MIREDS = 16396

    // What ColorMode and EnhancedColorMode say.
    private const val COLOR_MODE_XY = 1
    private const val COLOR_MODE_TEMPERATURE = 2
    private const val COLOR_MODE_ENHANCED_HUE = 3

    private const val MAX_HUE_OR_SATURATION = 254.0
    private const val XY_SCALE = 65536.0

    private const val COMMAND_MOVE_TO_COLOR_TEMPERATURE = "MoveToColorTemperature"

    /** Power Source feature bit: battery. */
    private const val FEATURE_BATTERY = 0x2

    /**
     * Device types that describe a node's plumbing, not something a person
     * operates: root node, power source, the two OTA roles, aggregator. An
     * endpoint made only of these is not a row.
     */
    private val UTILITY_DEVICE_TYPES = setOf(22L, 17L, 18L, 20L, 14L)

    private val LIGHT_TYPES = setOf(256L, 257L, 268L, 269L)
    private val PLUG_TYPES = setOf(266L, 267L, 271L, 272L)
    private val SENSOR_TYPES = setOf(21L, 262L, 263L, 770L, 773L, 774L, 775L)
    private val THERMOSTAT_TYPES = setOf(769L)
    private val SPEAKER_TYPES = setOf(34L)

    // ---- ids ------------------------------------------------------------------------

    /** The bridge's own id on the hub with [hubDeviceId] — two hubs are two bridges. */
    fun bridgeId(hubDeviceId: String): String = "$BRIDGE_ID:$hubDeviceId"

    fun deviceId(bridgeId: String, nodeId: Long, endpointId: Int): String =
        "$bridgeId:$nodeId:$endpointId"

    /** Where a row's commands go. */
    data class Address(val nodeId: Long, val endpointId: Int)

    // ---- server info ----------------------------------------------------------------

    /** What the server says about itself on connect. Never carries the Wi-Fi passphrase. */
    data class ServerInfo(
        val sdkVersion: String,
        val schemaVersion: Int,
        val wifiCredentialsSet: Boolean,
        val wifiSsid: String,
        val bluetoothEnabled: Boolean,
    )

    /** A server info object, or `null` when [message] is something else. */
    fun parseServerInfo(message: JsonObject): ServerInfo? {
        if ("message_id" in message || "event" in message) return null
        val schema = message.long("schema_version") ?: return null
        return ServerInfo(
            sdkVersion = BridgeText.sanitise(message.string("sdk_version")),
            schemaVersion = schema.toInt(),
            wifiCredentialsSet = message.boolean("wifi_credentials_set") ?: false,
            wifiSsid = BridgeText.sanitise(message.string("wifi_ssid")),
            bluetoothEnabled = message.boolean("bluetooth_enabled") ?: false,
        )
    }

    // ---- nodes ----------------------------------------------------------------------

    /** One commissioned node as the bridge holds it: reachability and its attribute cache. */
    data class Node(
        val nodeId: Long,
        val available: Boolean,
        val attributes: Map<String, JsonElement>,
    ) {
        /** This node with one attribute report applied. */
        fun withAttribute(path: String, value: JsonElement): Node =
            if (path !in attributes && attributes.size >= MAX_ATTRIBUTES_PER_NODE) this
            else copy(attributes = attributes + (path to value))
    }

    /** A node object from `start_listening`, `node_added` or `node_updated`; `null` when malformed. */
    fun parseNode(element: JsonElement?): Node? {
        val obj = element as? JsonObject ?: return null
        val nodeId = obj.long("node_id") ?: return null
        val attributes = (obj["attributes"] as? JsonObject).orEmpty()
        return Node(
            nodeId = nodeId,
            available = obj.boolean("available") ?: false,
            attributes = attributes.entries.take(MAX_ATTRIBUTES_PER_NODE).associate { it.key to it.value },
        )
    }

    /** The node list of a `start_listening` / `get_nodes` result. Malformed entries are skipped. */
    fun parseNodes(result: JsonElement?): List<Node> =
        (result as? JsonArray).orEmpty().mapNotNull { parseNode(it) }

    /** A node id as events carry it: a JSON number, never a string. */
    fun nodeIdOf(element: JsonElement?): Long? =
        (element as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    /** An `attribute_updated` event's `[node_id, path, value]`, or `null` when malformed. */
    fun parseAttributeUpdate(data: JsonElement?): Triple<Long, String, JsonElement>? {
        val array = data as? JsonArray ?: return null
        if (array.size < 3) return null
        val nodeId = nodeIdOf(array[0]) ?: return null
        val path = (array[1] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return Triple(nodeId, path, array[2])
    }

    // ---- projection -----------------------------------------------------------------

    /** What the realm sees of the nodes: rows, their state, and where each row's commands go. */
    data class Projection(
        val devices: List<BridgeDevice>,
        val states: List<BridgeDeviceState>,
        val addresses: Map<String, Address>,
    )

    /**
     * The bridge's own row leads (it exists before anything is commissioned
     * and says whether the controller is reachable); then one row per
     * application endpoint, in node and endpoint order.
     */
    fun project(
        bridgeId: String,
        serverInfo: ServerInfo?,
        serverOnline: Boolean,
        nodes: Collection<Node>,
    ): Projection {
        val devices = ArrayList<BridgeDevice>()
        val states = ArrayList<BridgeDeviceState>()
        val addresses = LinkedHashMap<String, Address>()
        devices += bridgeSelfDevice(bridgeId, serverInfo)
        states += BridgeDeviceState(deviceId = bridgeId, online = serverOnline)
        for (node in nodes.sortedBy { it.nodeId }) {
            val endpoints = applicationEndpoints(node)
            for (endpoint in endpoints) {
                if (devices.size > MAX_DEVICES) break
                val id = deviceId(bridgeId, node.nodeId, endpoint)
                devices += deviceOf(id, node, endpoint, severalEndpoints = endpoints.size > 1)
                states += stateOf(id, node, endpoint, serverOnline)
                addresses[id] = Address(node.nodeId, endpoint)
            }
        }
        return Projection(devices, states, addresses)
    }

    /** The bridge's own row. It can admit nothing from the realm yet, so it advertises no capability. */
    fun bridgeSelfDevice(bridgeId: String, serverInfo: ServerInfo?): BridgeDevice = BridgeDevice(
        deviceId = bridgeId,
        kind = HomeDevice.KIND_BRIDGE,
        manufacturer = "matter.js",
        model = serverInfo?.sdkVersion.orEmpty(),
        defaultName = "Matter bridge",
    )

    /** Endpoints of [node] that are devices: not the root, and not made only of utility device types. */
    fun applicationEndpoints(node: Node): List<Int> =
        node.attributes.keys.asSequence()
            .mapNotNull { it.substringBefore('/').toIntOrNull() }
            .filter { it != 0 }
            .distinct()
            .sorted()
            .filter { endpoint ->
                val types = deviceTypes(node, endpoint)
                types.isEmpty() || types.any { it !in UTILITY_DEVICE_TYPES }
            }
            .toList()

    private fun deviceOf(id: String, node: Node, endpoint: Int, severalEndpoints: Boolean): BridgeDevice {
        val capabilities = capabilitiesOf(node, endpoint)
        // A device behind a Matter bridge describes itself on its own
        // endpoint; anything else is described once, on the root.
        val bridged = node.has(endpoint, CLUSTER_BRIDGED_DEVICE_BASIC_INFORMATION)
        fun described(attribute: Int): String? =
            if (bridged) node.text(endpoint, CLUSTER_BRIDGED_DEVICE_BASIC_INFORMATION, attribute)
            else node.text(0, CLUSTER_BASIC_INFORMATION, attribute)

        val vendor = BridgeText.sanitise(described(1))
        val product = BridgeText.sanitise(described(3))
        val label = BridgeText.sanitise(described(5))
        val base = label.ifBlank { product }.ifBlank { "Matter device" }
        val extras = buildJsonObject {
            put("node_id", node.nodeId)
            put("endpoint", endpoint)
            node.number(0, CLUSTER_BASIC_INFORMATION, 2)?.let { put("vendor_id", it.toLong()) }
            node.number(0, CLUSTER_BASIC_INFORMATION, 4)?.let { put("product_id", it.toLong()) }
            node.text(0, CLUSTER_BASIC_INFORMATION, 10)
                ?.let { put("software", BridgeText.sanitise(it, 32)) }
            if (HomeDevice.CAP_COLOR_TEMP in capabilities) {
                val coolest = node.number(endpoint, CLUSTER_COLOR_CONTROL, ATTR_COLOR_TEMP_PHYSICAL_MIN_MIREDS)
                val warmest = node.number(endpoint, CLUSTER_COLOR_CONTROL, ATTR_COLOR_TEMP_PHYSICAL_MAX_MIREDS)
                if (coolest != null && warmest != null) {
                    put(HomeDevice.EXTRA_COLOR_TEMP_MIN_MIREDS, coolest.toInt())
                    put(HomeDevice.EXTRA_COLOR_TEMP_MAX_MIREDS, warmest.toInt())
                }
            }
        }
        return BridgeDevice(
            deviceId = id,
            kind = kindOf(deviceTypes(node, endpoint), capabilities),
            manufacturer = vendor,
            model = product,
            capabilityIds = capabilities,
            defaultName = if (severalEndpoints && !bridged) "$base $endpoint" else base,
            extras = extras.toString(),
        )
    }

    /** Capabilities from the clusters an endpoint serves — never from its device type. */
    fun capabilitiesOf(node: Node, endpoint: Int): List<String> {
        val capabilities = ArrayList<String>()
        if (node.has(endpoint, CLUSTER_ON_OFF)) capabilities += HomeDevice.CAP_POWER
        if (node.has(endpoint, CLUSTER_LEVEL_CONTROL)) capabilities += HomeDevice.CAP_LEVEL
        if (node.has(endpoint, CLUSTER_TEMPERATURE_MEASUREMENT)) capabilities += HomeDevice.CAP_TEMPERATURE
        if (node.has(endpoint, CLUSTER_RELATIVE_HUMIDITY_MEASUREMENT)) capabilities += HomeDevice.CAP_HUMIDITY
        if (batteryEndpoint(node, endpoint) != null) capabilities += HomeDevice.CAP_BATTERY
        if (node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_COLOR_TEMPERATURE)) {
            capabilities += HomeDevice.CAP_COLOR_TEMP
        }
        if (node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_HUE_SATURATION) ||
            node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_XY)
        ) {
            capabilities += HomeDevice.CAP_COLOR
        }
        return capabilities
    }

    /** Whether a colour goes to [endpoint] as xy: it does not take hue and saturation. */
    fun colorsByXy(node: Node, endpoint: Int): Boolean =
        !node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_HUE_SATURATION) &&
            node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_XY)

    /** Which of the two the light shows; a light holds a white tone and a colour at once. */
    private fun colorModeOf(node: Node, endpoint: Int): String? {
        val mode = node.number(endpoint, CLUSTER_COLOR_CONTROL, ATTR_ENHANCED_COLOR_MODE)
            ?: node.number(endpoint, CLUSTER_COLOR_CONTROL, ATTR_COLOR_MODE)
            ?: return null
        return if (mode.toInt() == COLOR_MODE_TEMPERATURE) DeviceState.COLOR_MODE_TEMP else DeviceState.COLOR_MODE_COLOR
    }

    /**
     * The colour the light holds, as hue in degrees and saturation in
     * percent. A light that takes both forms keeps the one it was last set
     * by current, so the mode says which to read.
     */
    private fun colorOf(node: Node, endpoint: Int): Pair<Int, Int>? {
        fun number(attribute: Int) = node.number(endpoint, CLUSTER_COLOR_CONTROL, attribute)
        val mode = (number(ATTR_ENHANCED_COLOR_MODE) ?: number(ATTR_COLOR_MODE))?.toInt()
        val saturation = number(ATTR_CURRENT_SATURATION)
            ?.let { Math.round(it * 100 / MAX_HUE_OR_SATURATION).toInt().coerceIn(0, 100) }
        val hue = when (mode) {
            COLOR_MODE_ENHANCED_HUE -> number(ATTR_ENHANCED_CURRENT_HUE)?.let { Math.round(it * 360 / XY_SCALE).toInt() }
            else -> null
        } ?: number(ATTR_CURRENT_HUE)?.let { Math.round(it * 360 / MAX_HUE_OR_SATURATION).toInt() }
        val byHue = if (hue != null && saturation != null &&
            node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_HUE_SATURATION)
        ) {
            hue.mod(360) to saturation
        } else {
            null
        }
        val x = number(ATTR_CURRENT_X)
        val y = number(ATTR_CURRENT_Y)
        val byXy = if (x != null && y != null && node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_XY)) {
            LightColorMath.xyToHueSaturation(x / XY_SCALE, y / XY_SCALE)
        } else {
            null
        }
        return if (mode == COLOR_MODE_XY) byXy ?: byHue else byHue ?: byXy
    }

    private fun kindOf(deviceTypes: List<Long>, capabilities: List<String>): String = when {
        deviceTypes.any { it in LIGHT_TYPES } -> HomeDevice.KIND_LIGHT
        deviceTypes.any { it in PLUG_TYPES } -> HomeDevice.KIND_PLUG
        deviceTypes.any { it in THERMOSTAT_TYPES } -> HomeDevice.KIND_THERMOSTAT
        deviceTypes.any { it in SPEAKER_TYPES } -> HomeDevice.KIND_SPEAKER
        deviceTypes.any { it in SENSOR_TYPES } -> HomeDevice.KIND_SENSOR
        HomeDevice.CAP_TEMPERATURE in capabilities ||
            HomeDevice.CAP_HUMIDITY in capabilities -> HomeDevice.KIND_SENSOR

        else -> HomeDevice.KIND_OTHER
    }

    /** An endpoint's device type ids (Descriptor `DeviceTypeList`, a list of `{"0": type, "1": revision}`). */
    private fun deviceTypes(node: Node, endpoint: Int): List<Long> =
        (node.attributes[path(endpoint, CLUSTER_DESCRIPTOR, 0)] as? JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("0") as? JsonPrimitive)?.longOrNull }

    private fun stateOf(id: String, node: Node, endpoint: Int, serverOnline: Boolean): BridgeDeviceState {
        // A bridged device has its own reachability; everything else shares the node's.
        val reachable = node.boolean(endpoint, CLUSTER_BRIDGED_DEVICE_BASIC_INFORMATION, 17) ?: true
        val battery = batteryEndpoint(node, endpoint)
        val color = colorOf(node, endpoint)
        return BridgeDeviceState(
            deviceId = id,
            online = serverOnline && node.available && reachable,
            powerOn = node.boolean(endpoint, CLUSTER_ON_OFF, 0),
            levelPercent = node.number(endpoint, CLUSTER_LEVEL_CONTROL, 0)
                ?.let { levelToPercent(it.toInt()) },
            // Both measurements are reported in hundredths.
            temperatureDeciC = node.number(endpoint, CLUSTER_TEMPERATURE_MEASUREMENT, 0)
                ?.let { Math.round(it / 10.0).toInt() },
            humidityPercent = node.number(endpoint, CLUSTER_RELATIVE_HUMIDITY_MEASUREMENT, 0)
                ?.let { Math.round(it / 100.0).toInt().coerceIn(0, 100) },
            // BatPercentRemaining counts half percents.
            batteryPercent = battery?.let { node.number(it, CLUSTER_POWER_SOURCE, 12) }
                ?.let { (it / 2).toInt().coerceIn(0, 100) },
            colorTempMireds = node.number(endpoint, CLUSTER_COLOR_CONTROL, ATTR_COLOR_TEMPERATURE_MIREDS)
                ?.takeIf { node.feature(endpoint, CLUSTER_COLOR_CONTROL, FEATURE_COLOR_TEMPERATURE) }
                ?.toInt(),
            colorHue = color?.first,
            colorSaturation = color?.second,
            colorMode = colorModeOf(node, endpoint),
        )
    }

    /**
     * The endpoint whose Power Source cluster describes a battery for
     * [endpoint]: its own, else the root's (a battery belongs to the node,
     * and every row of the node reports it).
     */
    private fun batteryEndpoint(node: Node, endpoint: Int): Int? =
        listOf(endpoint, 0).firstOrNull { node.feature(it, CLUSTER_POWER_SOURCE, FEATURE_BATTERY) }

    // ---- units ----------------------------------------------------------------------

    /** Level Control level (0..[MAX_LEVEL]) → `levelPercent`. The rounding zigbee2mqtt's brightness uses. */
    fun levelToPercent(level: Int): Int {
        val clamped = level.coerceIn(0, MAX_LEVEL)
        return (clamped * 100 + MAX_LEVEL / 2) / MAX_LEVEL
    }

    /** `levelPercent` (1..100) → a level a light accepts (1..[MAX_LEVEL]). */
    fun percentToLevel(percent: Int): Int =
        ((percent.coerceIn(0, 100) * MAX_LEVEL + 50) / 100).coerceAtLeast(1)

    // ---- commands -------------------------------------------------------------------

    /** One cluster command, as `device_command` takes it. */
    data class ClusterCommand(val clusterId: Int, val name: String, val payload: JsonObject)

    /**
     * Our capability verb → a cluster command, or `null` when the pair is
     * not expressible (the caller reports UNSUPPORTED; it never guesses).
     * `setLevel 0` is an explicit `Off`: our schema says level 0 means off,
     * and a light's level scale does not reach it.
     */
    fun command(verb: String, argValue: String, colorsByXy: Boolean = false): ClusterCommand? = when (verb) {
        DeviceCommand.VERB_SET_POWER -> when (argValue) {
            DeviceCommand.ARG_ON -> ClusterCommand(CLUSTER_ON_OFF, "On", EMPTY)
            DeviceCommand.ARG_OFF -> ClusterCommand(CLUSTER_ON_OFF, "Off", EMPTY)
            else -> null
        }

        DeviceCommand.VERB_TOGGLE -> ClusterCommand(CLUSTER_ON_OFF, "Toggle", EMPTY)

        DeviceCommand.VERB_SET_LEVEL -> {
            val percent = argValue.trim().toIntOrNull()
            when {
                percent == null -> null
                percent <= 0 -> ClusterCommand(CLUSTER_ON_OFF, "Off", EMPTY)
                else -> ClusterCommand(
                    CLUSTER_LEVEL_CONTROL,
                    "MoveToLevelWithOnOff",
                    buildJsonObject {
                        put("level", percentToLevel(percent))
                        put("transitionTime", 0)
                        put("optionsMask", 0)
                        put("optionsOverride", 0)
                    },
                )
            }
        }

        DeviceCommand.VERB_SET_COLOR_TEMP -> DeviceCommand.parseColorTempArg(argValue)?.let { mireds ->
            ClusterCommand(
                CLUSTER_COLOR_CONTROL,
                COMMAND_MOVE_TO_COLOR_TEMPERATURE,
                buildJsonObject {
                    put("colorTemperatureMireds", mireds)
                    colorCommandTail()
                },
            )
        }

        DeviceCommand.VERB_SET_COLOR -> DeviceCommand.parseColorArg(argValue)?.let { (hue, saturation) ->
            if (colorsByXy) {
                val (x, y) = LightColorMath.hueSaturationToXy(hue, saturation)
                ClusterCommand(
                    CLUSTER_COLOR_CONTROL,
                    "MoveToColor",
                    buildJsonObject {
                        // 0xFEFF is the highest value either coordinate takes.
                        put("colorX", Math.round(x * XY_SCALE).toInt().coerceIn(0, 0xFEFF))
                        put("colorY", Math.round(y * XY_SCALE).toInt().coerceIn(0, 0xFEFF))
                        colorCommandTail()
                    },
                )
            } else {
                ClusterCommand(
                    CLUSTER_COLOR_CONTROL,
                    "MoveToHueAndSaturation",
                    buildJsonObject {
                        put("hue", Math.round(hue * MAX_HUE_OR_SATURATION / 360).toInt().coerceIn(0, 254))
                        put("saturation", Math.round(saturation * MAX_HUE_OR_SATURATION / 100).toInt().coerceIn(0, 254))
                        colorCommandTail()
                    },
                )
            }
        }

        else -> null
    }

    /** At once, and with the light's own options: a light that is off keeps what it is told for later or ignores it. */
    private fun kotlinx.serialization.json.JsonObjectBuilder.colorCommandTail() {
        put("transitionTime", 0)
        put("optionsMask", 0)
        put("optionsOverride", 0)
    }

    /** The capability a row must advertise for [command] to make sense on it. */
    fun capabilityFor(command: ClusterCommand): String = when (command.clusterId) {
        CLUSTER_LEVEL_CONTROL -> HomeDevice.CAP_LEVEL
        CLUSTER_COLOR_CONTROL ->
            if (command.name == COMMAND_MOVE_TO_COLOR_TEMPERATURE) HomeDevice.CAP_COLOR_TEMP else HomeDevice.CAP_COLOR
        else -> HomeDevice.CAP_POWER
    }

    /** The `device_command` arguments for [command] at [address]. */
    fun deviceCommandArgs(address: Address, command: ClusterCommand): JsonObject = buildJsonObject {
        put("node_id", address.nodeId)
        put("endpoint_id", address.endpointId)
        put("cluster_id", command.clusterId)
        put("command_name", command.name)
        put("payload", command.payload)
    }

    // ---- commissioning --------------------------------------------------------------

    /**
     * A setup code as a person types it → what `commission_with_code` takes,
     * or `null` when it cannot be one. A manual code is 11 or 21 digits,
     * printed in groups; a QR payload starts `MT:`.
     */
    fun normaliseSetupCode(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("MT:", ignoreCase = true)) {
            val payload = trimmed.substring(3)
            val valid = payload.length >= 19 && payload.all { it in '0'..'9' || it in 'A'..'Z' || it == '-' || it == '.' }
            return if (valid) "MT:$payload" else null
        }
        val digits = trimmed.filterNot { it == '-' || it.isWhitespace() }
        return digits.takeIf { it.all(Char::isDigit) && (it.length == 11 || it.length == 21) }
    }

    // ---- helpers --------------------------------------------------------------------

    private val EMPTY = JsonObject(emptyMap())

    fun path(endpoint: Int, cluster: Int, attribute: Int): String = "$endpoint/$cluster/$attribute"

    /** Whether [endpoint] serves [cluster]: its server list says so, or it reports an attribute of it. */
    private fun Node.has(endpoint: Int, cluster: Int): Boolean {
        val serverList = attributes[path(endpoint, CLUSTER_DESCRIPTOR, 1)] as? JsonArray
        if (serverList != null) {
            return serverList.any { (it as? JsonPrimitive)?.longOrNull == cluster.toLong() }
        }
        val prefix = "$endpoint/$cluster/"
        return attributes.keys.any { it.startsWith(prefix) }
    }

    private fun Node.feature(endpoint: Int, cluster: Int, bit: Int): Boolean =
        has(endpoint, cluster) &&
            (number(endpoint, cluster, ATTR_FEATURE_MAP)?.toLong() ?: 0L) and bit.toLong() != 0L

    private fun Node.primitive(endpoint: Int, cluster: Int, attribute: Int): JsonPrimitive? =
        (attributes[path(endpoint, cluster, attribute)] as? JsonPrimitive)?.takeIf { it != JsonNull }

    private fun Node.boolean(endpoint: Int, cluster: Int, attribute: Int): Boolean? =
        primitive(endpoint, cluster, attribute)?.takeIf { !it.isString }?.booleanOrNull

    private fun Node.number(endpoint: Int, cluster: Int, attribute: Int): Double? =
        primitive(endpoint, cluster, attribute)?.takeIf { !it.isString }?.doubleOrNull

    private fun Node.text(endpoint: Int, cluster: Int, attribute: Int): String? =
        primitive(endpoint, cluster, attribute)?.takeIf { it.isString }?.content

    private fun JsonObject.primitive(key: String): JsonPrimitive? =
        (this[key] as? JsonPrimitive)?.takeIf { it != JsonNull }

    private fun JsonObject.string(key: String): String? = primitive(key)?.content

    private fun JsonObject.long(key: String): Long? = primitive(key)?.takeIf { !it.isString }?.longOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
        primitive(key)?.takeIf { !it.isString }?.booleanOrNull

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()
}
