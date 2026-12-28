package app.tenshu.hub

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.DeviceState
import org.tenshu.home.device.HomeDevice

/**
 * The pure [Matter] contract against recorded and hand-written payloads
 * ([MatterFixtures]): which endpoints are rows, what they can do, what state
 * they are in, and what our verbs become.
 */
class MatterMappingTest {

    private fun project(vararg node: String, online: Boolean = true): Matter.Projection =
        Matter.project(
            bridgeId = MatterFixtures.BRIDGE_ID,
            serverInfo = Matter.parseServerInfo(Json.parseToJsonElement(MatterFixtures.SERVER_INFO) as JsonObject),
            serverOnline = online,
            nodes = Matter.parseNodes(Json.parseToJsonElement(MatterFixtures.nodes(*node))),
        )

    // ---- the recorded bulb -----------------------------------------------------------

    @Test
    fun theRecordedBulbIsOneLightRowBehindTheBridgeRow() {
        val projection = project(MatterFixtures.LIGHT_NODE)

        assertEquals(listOf(MatterFixtures.BRIDGE_ID, MatterFixtures.LIGHT_ID), projection.devices.map { it.deviceId })
        val bridge = projection.devices.first()
        assertEquals(HomeDevice.KIND_BRIDGE, bridge.kind)
        assertEquals("matter-server/1.6.2 (matter.js/0.18.2)", bridge.model)
        assertTrue(bridge.capabilityIds.isEmpty(), "nothing can be admitted through this row yet")

        val light = projection.devices.last()
        assertEquals(HomeDevice.KIND_LIGHT, light.kind)
        assertEquals("MOES", light.manufacturer)
        assertEquals("MOES Matter Light", light.model)
        assertEquals("MOES Matter Light", light.defaultName, "an empty node label falls back to the product name")
        assertEquals(
            listOf(HomeDevice.CAP_POWER, HomeDevice.CAP_LEVEL, HomeDevice.CAP_COLOR_TEMP, HomeDevice.CAP_COLOR),
            light.capabilityIds,
        )
        assertEquals(
            """{"node_id":3,"endpoint":1,"vendor_id":5245,"product_id":1412,"software":"1.0.21",""" +
                """"colorTempMinMireds":153,"colorTempMaxMireds":370}""",
            light.extras,
        )
        assertEquals(Matter.Address(nodeId = 3, endpointId = 1), projection.addresses[MatterFixtures.LIGHT_ID])
    }

    @Test
    fun theRecordedBulbsStateIsOnFullAndWarm() {
        val state = project(MatterFixtures.LIGHT_NODE).states.last()

        assertEquals(MatterFixtures.LIGHT_ID, state.deviceId)
        assertTrue(state.online)
        assertEquals(true, state.powerOn)
        assertEquals(100, state.levelPercent)
        assertEquals(370, state.colorTempMireds)
        assertEquals(DeviceState.COLOR_MODE_TEMP, state.colorMode)
        assertEquals(0 to 100, state.colorHue to state.colorSaturation, "the colour it holds while it shows a white")
        assertNull(state.batteryPercent, "a mains bulb's null battery reading is not a battery")
        assertNull(state.temperatureDeciC)
    }

    // ---- which endpoints are rows ----------------------------------------------------

    @Test
    fun everyApplicationEndpointIsARowAndUtilityEndpointsAreNot() {
        val projection = project(MatterFixtures.STRIP_NODE)

        assertEquals(
            listOf(MatterFixtures.BRIDGE_ID, "matter:hub-1:7:1", "matter:hub-1:7:2"),
            projection.devices.map { it.deviceId },
            "the root and the power-source endpoint are plumbing",
        )
        assertEquals(listOf("Strip 1", "Strip 2"), projection.devices.drop(1).map { it.defaultName })
        assertTrue(projection.devices.drop(1).all { it.kind == HomeDevice.KIND_PLUG })
        assertEquals(listOf(true, false), projection.states.drop(1).map { it.powerOn })
    }

    @Test
    fun aBatteryOnTheRootIsReportedByEveryRowOfTheNode() {
        val projection = project(MatterFixtures.STRIP_NODE)

        assertTrue(projection.devices.drop(1).all { HomeDevice.CAP_BATTERY in it.capabilityIds })
        assertEquals(listOf(90, 90), projection.states.drop(1).map { it.batteryPercent }, "180 half percents")
    }

    @Test
    fun aBridgedDeviceDescribesItselfAndHasItsOwnReachability() {
        val projection = project(MatterFixtures.BRIDGED_NODE)

        val lamp = projection.devices.single { it.deviceId == "matter:hub-1:11:2" }
        assertEquals(2, projection.devices.size, "the aggregator endpoint is not a device")
        assertEquals("LampCo", lamp.manufacturer)
        assertEquals("Desk", lamp.defaultName)
        assertEquals(HomeDevice.KIND_LIGHT, lamp.kind)
        assertFalse(HomeDevice.CAP_COLOR_TEMP in lamp.capabilityIds)
        val state = projection.states.single { it.deviceId == lamp.deviceId }
        assertFalse(state.online, "the bridge is reachable, the lamp behind it is not")
        assertEquals(50, state.levelPercent)
    }

    // ---- units -----------------------------------------------------------------------

    @Test
    fun sensorReadingsComeInHundredthsAndBatteryInHalfPercents() {
        val projection = project(MatterFixtures.SENSOR_NODE)

        val sensor = projection.devices.last()
        assertEquals(HomeDevice.KIND_SENSOR, sensor.kind)
        assertEquals("Hall", sensor.defaultName, "a node label wins over the product name")
        assertEquals(
            listOf(HomeDevice.CAP_TEMPERATURE, HomeDevice.CAP_HUMIDITY, HomeDevice.CAP_BATTERY),
            sensor.capabilityIds,
        )
        val state = projection.states.last()
        assertEquals(215, state.temperatureDeciC, "21.47 °C")
        assertEquals(46, state.humidityPercent, "45.5 %")
        assertEquals(18, state.batteryPercent, "37 half percents")
        assertNull(state.powerOn)
    }

    @Test
    fun levelUsesTheSameRoundingAsTheZigbeeBridgeAndNeverSendsZero() {
        for (level in 0..Matter.MAX_LEVEL) {
            assertEquals(Zigbee2Mqtt.brightnessToPercent(level), Matter.levelToPercent(level))
        }
        for (percent in 1..100) {
            val level = Matter.percentToLevel(percent)
            assertTrue(level in 1..Matter.MAX_LEVEL)
            assertEquals(percent, Matter.levelToPercent(level), "$percent% survives the round trip")
        }
    }

    // ---- liveness --------------------------------------------------------------------

    @Test
    fun anUnreachableNodeIsOfflineAndAMissingControllerTakesEveryRowWithIt() {
        val unreachable = MatterFixtures.LIGHT_NODE.replace("\"available\": true", "\"available\": false")
        assertFalse(project(unreachable).states.last().online)
        assertTrue(project(unreachable).states.first().online, "the controller itself is still there")

        assertTrue(project(MatterFixtures.LIGHT_NODE, online = false).states.none { it.online })
    }

    // ---- untrusted input -------------------------------------------------------------

    @Test
    fun deviceSuppliedTextIsSanitisedAndBounded() {
        val hostile = MatterFixtures.SENSOR_NODE
            .replace("\"Hall\"", "\"Hall\\n\\u001b[31mOWNED" + "x".repeat(200) + "\"")
            .replace("\"Acme\"", "\"A\\tc\\u0000me\"")
        val sensor = project(hostile).devices.last()

        assertTrue(sensor.defaultName.length <= BridgeText.MAX_TEXT_LENGTH)
        assertTrue(sensor.defaultName.none { it.isISOControl() })
        assertTrue(sensor.defaultName.startsWith("Hall [31mOWNED"), "a control character becomes a space, not nothing")
        assertEquals("A c me", sensor.manufacturer)
    }

    @Test
    fun malformedNodesAndEventsAreSkippedNotFatal() {
        val nodes = Matter.parseNodes(
            Json.parseToJsonElement("""[42, {"no_id": true}, {"node_id": "three"}, {"node_id": 5}]"""),
        )
        assertEquals(listOf(5L), nodes.map { it.nodeId })
        assertFalse(nodes.single().available, "a node that does not say it is available is not")
        assertTrue(Matter.parseNodes(JsonPrimitive("nonsense")).isEmpty())

        assertNull(Matter.parseAttributeUpdate(Json.parseToJsonElement("""[3, "1/6/0"]""")))
        assertNull(Matter.parseAttributeUpdate(Json.parseToJsonElement("""["3", "1/6/0", true]""")))
        assertNull(Matter.parseAttributeUpdate(Json.parseToJsonElement("""{"node_id": 3}""")))
        assertEquals(
            Triple(3L, "1/6/0", JsonPrimitive(false)),
            Matter.parseAttributeUpdate(Json.parseToJsonElement("""[3, "1/6/0", false]""")),
        )
    }

    @Test
    fun theRowBudgetHoldsWhateverTheNetworkAnnounces() {
        val many = (1..Matter.MAX_DEVICES + 50).joinToString(",", "[", "]") {
            """{"node_id": $it, "available": true, "attributes": {"1/29/0": [{"0": 256, "1": 1}], "1/6/0": true}}"""
        }
        val projection = Matter.project(
            MatterFixtures.BRIDGE_ID, null, true, Matter.parseNodes(Json.parseToJsonElement(many)),
        )
        assertEquals(Matter.MAX_DEVICES + 1, projection.devices.size, "the bridge row plus the budget")
    }

    // ---- server info -----------------------------------------------------------------

    @Test
    fun serverInfoIsReadFromTheHelloAndNothingElseIsMistakenForIt() {
        val info = assertNotNull(
            Matter.parseServerInfo(Json.parseToJsonElement(MatterFixtures.SERVER_INFO) as JsonObject),
        )
        assertEquals(15, info.schemaVersion)
        assertTrue(info.wifiCredentialsSet)
        assertEquals("HomeNetwork", info.wifiSsid)
        assertTrue(info.bluetoothEnabled)

        fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject
        assertNull(Matter.parseServerInfo(obj("""{"message_id": "1", "result": {"schema_version": 15}}""")))
        assertNull(Matter.parseServerInfo(obj(MatterFixtures.attributeUpdated(3, "1/6/0", "true"))))
    }

    // ---- commands --------------------------------------------------------------------

    // ---- colour ---------------------------------------------------------------------

    private fun lightWith(vararg attributes: Pair<String, String>): Matter.Node {
        var node = Matter.parseNodes(Json.parseToJsonElement(MatterFixtures.nodes(MatterFixtures.LIGHT_NODE))).single()
        attributes.forEach { (path, value) -> node = node.withAttribute(path, Json.parseToJsonElement(value)) }
        return node
    }

    private fun stateOf(node: Matter.Node): BridgeDeviceState =
        Matter.project(MatterFixtures.BRIDGE_ID, null, true, listOf(node)).states.last()

    @Test
    fun aLightSetToAColourReportsItInDegreesAndPercent() {
        // What the bulb reports once it took MoveToHueAndSaturation(85, 127).
        val state = stateOf(lightWith("1/768/0" to "85", "1/768/1" to "127", "1/768/8" to "0", "1/768/16385" to "0"))

        assertEquals(DeviceState.COLOR_MODE_COLOR, state.colorMode)
        assertEquals(120, state.colorHue)
        assertEquals(50, state.colorSaturation)
        assertEquals(370, state.colorTempMireds, "the white it holds meanwhile")
    }

    @Test
    fun aLightInXyModeIsReadFromItsXy() {
        val (x, y) = LightColorMath.hueSaturationToXy(240, 100)
        val state = stateOf(
            lightWith(
                "1/768/3" to Math.round(x * 65536).toString(),
                "1/768/4" to Math.round(y * 65536).toString(),
                "1/768/8" to "1",
                "1/768/16385" to "1",
            ),
        )

        assertEquals(DeviceState.COLOR_MODE_COLOR, state.colorMode)
        assertEquals(240, state.colorHue, "not the hue attribute, which is stale in this mode")
        assertEquals(100, state.colorSaturation)
    }

    @Test
    fun aLightWithOnlyAWhiteToneHasNoColour() {
        // Feature map 0x10: colour temperature and nothing else.
        val node = lightWith("1/768/65532" to "16")
        val projection = Matter.project(MatterFixtures.BRIDGE_ID, null, true, listOf(node))

        assertEquals(
            listOf(HomeDevice.CAP_POWER, HomeDevice.CAP_LEVEL, HomeDevice.CAP_COLOR_TEMP),
            projection.devices.last().capabilityIds,
        )
        assertNull(projection.states.last().colorHue)
        assertEquals(DeviceState.COLOR_MODE_TEMP, projection.states.last().colorMode)
    }

    @Test
    fun colourVerbsBecomeColorControlCommands() {
        val white = assertNotNull(Matter.command(DeviceCommand.VERB_SET_COLOR_TEMP, "250"))
        assertEquals(Matter.CLUSTER_COLOR_CONTROL, white.clusterId)
        assertEquals("MoveToColorTemperature", white.name)
        assertEquals(
            """{"colorTemperatureMireds":250,"transitionTime":0,"optionsMask":0,"optionsOverride":0}""",
            white.payload.toString(),
        )
        assertEquals(HomeDevice.CAP_COLOR_TEMP, Matter.capabilityFor(white))

        val colour = assertNotNull(Matter.command(DeviceCommand.VERB_SET_COLOR, "120,50"))
        assertEquals("MoveToHueAndSaturation", colour.name)
        assertEquals(
            """{"hue":85,"saturation":127,"transitionTime":0,"optionsMask":0,"optionsOverride":0}""",
            colour.payload.toString(),
            "degrees and percent on the 0..254 scale",
        )
        assertEquals(HomeDevice.CAP_COLOR, Matter.capabilityFor(colour))

        val byXy = assertNotNull(Matter.command(DeviceCommand.VERB_SET_COLOR, "0,100", colorsByXy = true))
        assertEquals("MoveToColor", byXy.name)
        assertEquals(
            """{"colorX":45915,"colorY":19615,"transitionTime":0,"optionsMask":0,"optionsOverride":0}""",
            byXy.payload.toString(),
        )
        assertEquals(HomeDevice.CAP_COLOR, Matter.capabilityFor(byXy))

        assertNull(Matter.command(DeviceCommand.VERB_SET_COLOR_TEMP, "warm"))
        assertNull(Matter.command(DeviceCommand.VERB_SET_COLOR_TEMP, "5"), "no lamp shows 200 000 K")
        assertNull(Matter.command(DeviceCommand.VERB_SET_COLOR, "120"))
        assertNull(Matter.command(DeviceCommand.VERB_SET_COLOR, "120,140"))
    }

    @Test
    fun aLightThatTakesHueAndSaturationIsNotSentXy() {
        assertFalse(Matter.colorsByXy(lightWith(), 1), "the recorded bulb takes both")
        assertTrue(Matter.colorsByXy(lightWith("1/768/65532" to "24"), 1), "xy and a white tone, no hue")
        assertFalse(Matter.colorsByXy(lightWith("1/768/65532" to "16"), 1))
    }

    @Test
    fun verbsBecomeClusterCommands() {
        assertEquals("On", Matter.command(DeviceCommand.VERB_SET_POWER, DeviceCommand.ARG_ON)?.name)
        assertEquals("Off", Matter.command(DeviceCommand.VERB_SET_POWER, DeviceCommand.ARG_OFF)?.name)
        assertEquals("Toggle", Matter.command(DeviceCommand.VERB_TOGGLE, "")?.name)

        val level = assertNotNull(Matter.command(DeviceCommand.VERB_SET_LEVEL, "65"))
        assertEquals(Matter.CLUSTER_LEVEL_CONTROL, level.clusterId)
        assertEquals(
            """{"level":165,"transitionTime":0,"optionsMask":0,"optionsOverride":0}""",
            level.payload.toString(),
            "65% of the 1..254 scale, with the fields the recorded controller accepted",
        )
        assertEquals(
            """{"node_id":3,"endpoint_id":1,"cluster_id":8,"command_name":"MoveToLevelWithOnOff",""" +
                """"payload":{"level":165,"transitionTime":0,"optionsMask":0,"optionsOverride":0}}""",
            Matter.deviceCommandArgs(Matter.Address(3, 1), level).toString(),
        )
    }

    @Test
    fun levelZeroIsAnExplicitOffAndNonsenseIsNoCommand() {
        val off = assertNotNull(Matter.command(DeviceCommand.VERB_SET_LEVEL, "0"))
        assertEquals(Matter.CLUSTER_ON_OFF to "Off", off.clusterId to off.name)

        assertNull(Matter.command(DeviceCommand.VERB_SET_LEVEL, "bright"))
        assertNull(Matter.command(DeviceCommand.VERB_SET_POWER, "maybe"))
        assertNull(Matter.command(DeviceCommand.VERB_PERMIT_JOIN, "60"))
        assertNull(Matter.command("selfDestruct", ""))
    }

    // ---- setup codes -----------------------------------------------------------------

    @Test
    fun setupCodesAreAcceptedAsPrintedAndNothingElseIs() {
        assertEquals("34970112332", Matter.normaliseSetupCode(" 3497-011-2332 "))
        assertEquals("34970112332", Matter.normaliseSetupCode("3497 011 2332"))
        assertEquals("123456789012345678901", Matter.normaliseSetupCode("123456789012345678901"))
        assertEquals("MT:Y.K9042C00KA0648G00", Matter.normaliseSetupCode("MT:Y.K9042C00KA0648G00"))

        assertNull(Matter.normaliseSetupCode("1234"))
        assertNull(Matter.normaliseSetupCode("3497-011-233x"))
        assertNull(Matter.normaliseSetupCode("MT:short"))
        assertNull(Matter.normaliseSetupCode("MT:Y.K9042C00KA0648G00; rm -rf /"))
        assertNull(Matter.normaliseSetupCode(""))
    }
}
