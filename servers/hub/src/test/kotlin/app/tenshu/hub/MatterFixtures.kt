package app.tenshu.hub

/**
 * matter.js server payloads for the hardware-free Matter tests.
 *
 * [SERVER_INFO], [LIGHT_NODE] and the event and error shapes were **recorded
 * from matter-server 1.6.2** driving a colour-temperature Wi-Fi bulb
 * (the network name and fabric id replaced, the serial number and the
 * clusters no test reads removed). [STRIP_NODE], [SENSOR_NODE] and
 * [BRIDGED_NODE] are written by hand from the Matter data model, for shapes
 * no recorded device had.
 */
object MatterFixtures {

    const val HUB = "hub-1"
    const val BRIDGE_ID = "matter:hub-1"

    /** The recorded bulb: node 3, endpoint 1. */
    const val LIGHT_ID = "matter:hub-1:3:1"

    val SERVER_INFO = """
        {"fabric_id": 1, "compressed_fabric_id": 1234567890, "fabric_index": 1, "schema_version": 15,
        "min_supported_schema_version": 11, "sdk_version": "matter-server/1.6.2 (matter.js/0.18.2)",
        "wifi_credentials_set": true, "wifi_ssid": "HomeNetwork", "thread_credentials_set": false,
        "bluetooth_enabled": true, "ble_proxy_enabled": false, "controller_node_id": 112233}
    """.trimIndent()

    val LIGHT_NODE = """
        {"node_id": 3, "date_commissioned": "2026-12-27T19:12:43.631000",
        "last_interview": "2026-12-27T19:46:33.581000", "interview_version": 6, "available": true,
        "is_bridge": false, "attributes": {"0/29/65533": 1, "0/29/65532": 0, "0/29/0": [{"0": 22, "1": 1}],
        "0/29/1": [4, 29, 31, 40, 42, 43, 48, 49, 50, 51, 52, 54, 60, 62, 63, 64], "0/29/2": [41],
        "0/29/3": [1], "0/29/65531": [0, 1, 2, 3, 65528, 65529, 65531, 65532, 65533], "0/29/65529": [],
        "0/29/65528": [], "0/40/1": "MOES", "0/40/2": 5245, "0/40/3": "MOES Matter Light", "0/40/4": 1412,
        "0/40/5": "", "0/40/10": "1.0.21", "1/6/65532": 1, "1/6/65533": 4, "1/6/16384": true, "1/6/16385": 0,
        "1/6/16386": 0, "1/6/16387": null, "1/6/0": true,
        "1/6/65531": [0, 16384, 16385, 16386, 16387, 65528, 65529, 65531, 65532, 65533],
        "1/6/65529": [0, 1, 2, 64, 65, 66], "1/6/65528": [], "1/8/65532": 3, "1/8/65533": 5, "1/8/1": 0,
        "1/8/2": 1, "1/8/3": 254, "1/8/16384": null, "1/8/0": 254, "1/8/17": null, "1/8/15": 1,
        "1/8/65531": [0, 1, 2, 3, 15, 17, 16384, 65528, 65529, 65531, 65532, 65533],
        "1/8/65529": [0, 1, 2, 3, 4, 5, 6, 7], "1/8/65528": [], "1/29/65533": 1, "1/29/65532": 0,
        "1/29/0": [{"0": 269, "1": 1}], "1/29/1": [3, 4, 6, 8, 29, 768], "1/29/2": [], "1/29/3": [],
        "1/29/65531": [0, 1, 2, 3, 65528, 65529, 65531, 65532, 65533], "1/29/65529": [], "1/29/65528": [],
        "1/768/65532": 25, "1/768/0": 0, "1/768/1": 254, "1/768/3": 0, "1/768/4": 0, "1/768/7": 370,
        "1/768/16385": 2, "1/768/16395": 153, "1/768/16396": 370, "1/768/8": 2},
        "attribute_subscriptions": [], "matter_version": "<1.2.0", "endpoint_parents": {"1": 0}}
    """.trimIndent()

    /** A two-socket power strip on a battery-backed node: endpoints 1 and 2, battery on the root. */
    val STRIP_NODE = """
        {"node_id": 7, "available": true, "attributes": {
          "0/29/0": [{"0": 22, "1": 1}, {"0": 17, "1": 1}], "0/29/1": [29, 40, 47],
          "0/40/1": "Acme", "0/40/3": "Strip", "0/40/5": "",
          "0/47/65532": 2, "0/47/12": 180,
          "1/29/0": [{"0": 266, "1": 1}], "1/29/1": [6, 29], "1/6/0": true,
          "2/29/0": [{"0": 266, "1": 1}], "2/29/1": [6, 29], "2/6/0": false,
          "3/29/0": [{"0": 17, "1": 1}], "3/29/1": [29, 47]
        }}
    """.trimIndent()

    /** A temperature and humidity sensor reporting 21.47 °C and 45.5 %. */
    val SENSOR_NODE = """
        {"node_id": 9, "available": true, "attributes": {
          "0/29/0": [{"0": 22, "1": 1}], "0/40/1": "Acme", "0/40/3": "Climate", "0/40/5": "Hall",
          "1/29/0": [{"0": 770, "1": 1}, {"0": 775, "1": 1}], "1/29/1": [29, 47, 1026, 1029],
          "1/47/65532": 2, "1/47/12": 37,
          "1/1026/0": 2147, "1/1029/0": 4550
        }}
    """.trimIndent()

    /** A Matter bridge with one bridged lamp that describes itself and is unreachable. */
    val BRIDGED_NODE = """
        {"node_id": 11, "available": true, "attributes": {
          "0/29/0": [{"0": 22, "1": 1}], "0/40/1": "BridgeCo", "0/40/3": "Bridge",
          "1/29/0": [{"0": 14, "1": 1}], "1/29/1": [29],
          "2/29/0": [{"0": 257, "1": 1}, {"0": 19, "1": 1}], "2/29/1": [6, 8, 29, 57],
          "2/57/1": "LampCo", "2/57/3": "Bulb", "2/57/5": "Desk", "2/57/17": false,
          "2/6/0": true, "2/8/0": 127
        }}
    """.trimIndent()

    fun nodes(vararg node: String): String = node.joinToString(",", "[", "]")

    fun attributeUpdated(nodeId: Long, path: String, value: String): String =
        """{"event": "attribute_updated", "data": [$nodeId, "$path", $value]}"""
}
