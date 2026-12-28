package com.redwar.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Something in the game that was pointed at, from the answer to [Question.At].
 *
 * What kind of thing it is follows from the data that the game has about it. Updates of the game change most of the names in its
 * code, but not those of the data that is used here.
 */
class ElementInfo private constructor(
    /** What it is, such as `建筑 · 油井`. The name can be missing. */
    val title: String,
    val kind: String,
    val name: String?,
    /** What's worth knowing about it, as pairs of a name and a value. */
    val facts: List<Pair<String, String>>,
    /** The left and upper edge, width and height, in pixels of the surface. */
    val rect: List<Int>,
    /** Selects it by what's likely to stay the same in later versions of the game. */
    val selector: String,
    /** How many things are selected by that apart from their order, and which one of them it is. */
    val number: Int,
    val position: Int,
    /** What a click gets to, and what can be seen there. From the object itself to the outermost one that it's in. */
    val target: List<Level>,
    val picture: List<Level>,
    /** The one of these that has what the selector asks for. */
    val main: List<Level>,
    /** A better way to select it than all of that, if there is one for this kind of thing. See [Selectors.SHORTCUTS]. */
    val shortcut: String?,
) {
    /** An object, or something around it. */
    class Level(json: JSONObject) {
        private val names = json.getJSONArray("class").items<String>()
        private val name = (json.optString("name") + json.optString("changingName")).ifEmpty { null }

        /** Whether this isn't much larger than the object itself, so that it's probably about the same thing. */
        val isNear = json.optBoolean("near")

        /** What the game waits for to happen to it. */
        val events = json.optJSONArray("events")?.items<String>().orEmpty()

        /** How it looks at the moment, as far as that can change. */
        val state = listOfNotNull(
            json.optJSONArray("frame")?.items<Any>()?.let { (frame, frames, label) ->
                "第 $frame/$frames 帧" + if (label == JSONObject.NULL) "" else " $label"
            },
            "灰色".takeIf { json.optBoolean("gray") },
            "鼠标变手形".takeIf { json.optBoolean("buttonMode") },
            "不接收点击".takeIf { json.optBoolean("disabled") },
        )
        val data = json.optJSONArray("data")?.items<JSONObject>().orEmpty()
        val text: String? = json.optString("text").ifEmpty { null }
        val picture: String? = json.optString("picture").ifEmpty { null }

        val title = listOfNotNull(names.joinToString(" : "), name?.let { "“$it”" }).joinToString("  ")

        /** What a selector can ask for. */
        val conditions: List<String> = json.optJSONArray("conditions")?.items<String>().orEmpty() + data.flatMap(::conditionsOf).distinct()
    }

    companion object {
        /** Returns nothing if there's nothing at that place. */
        fun parse(answer: String): ElementInfo? {
            val json = JSONObject(answer)
            val element = json.optJSONObject("element") ?: return null
            val target = json.optJSONArray("target")?.items<JSONObject>()?.map(::Level).orEmpty()
            val picture = json.optJSONArray("picture")?.items<JSONObject>()?.map(::Level).orEmpty()
            val isPicture = element.getString("from") == "picture"
            // The picture is a part of the button then
            val main = if (isPicture || element.optString("basis") == "contents") picture else target
            // It can also be of something else, where the button is transparent
            val isPart = target.isEmpty() || picture.any { it.title == target.first().title }
            val levels = (if (isPicture) picture else if (isPart) target + picture else target).filter { it.isNear }
            val selector = element.optString("selector")
            val label = element.optString("label")
            val (kind, name, basics) = describe(levels, selector, label)
            // How many there are is only written on it
            val count = label.takeWhile(Char::isDigit).takeIf { kind == Selectors.BAG_ITEM && it.isNotEmpty() }
            val facts = if (count == null) basics else basics + ("数量" to count)
            val item = basics.toMap()["ID"]?.takeIf { kind == Selectors.BAG_ITEM }
            val state = levels.flatMap { it.state }.distinct()
            return ElementInfo(
                listOfNotNull(kind, name).joinToString(" · "),
                kind,
                name,
                if (state.isEmpty()) facts else facts + ("状态" to state.joinToString("，")),
                element.getJSONArray("rect").items(),
                selector,
                element.optInt("number"),
                element.optInt("place"),
                target,
                picture,
                main.ifEmpty { target + picture },
                item?.let { Selectors.bagItem(it, name.orEmpty()) },
            )
        }

        private fun describe(levels: List<Level>, selector: String, label: String): Triple<String, String?, List<Pair<String, String>>> {
            val data = levels.flatMap { it.data }
            for (kind in KINDS) {
                val source = data.firstNotNullOfOrNull { find(it, kind.keys) } ?: continue
                val name = source.at(kind.name)?.toString()?.lineSequence()?.first()
                return Triple(kind.title, name, kind.facts(source))
            }

            val picture = levels.firstNotNullOfOrNull { it.picture }?.let(::nameOf)
            val kind = when {
                levels.any { "click" in it.events || "mouseUp" in it.events } -> "按钮"
                levels.any { it.text != null } -> "文本"
                picture != null -> PICTURE
                else -> "元素"
            }
            val name = Regex("#(\\w+)$").find(selector)?.let { BUTTONS[it.groupValues[1]] }
                ?: label.ifEmpty { null }
                ?: if (picture?.contains("close", ignoreCase = true) == true) "关闭" else picture
            val facts = listOfNotNull(picture?.let { "图片" to it }) + factsOf(data.firstOrNull())
            return Triple(kind, name?.take(MAX_NAME), facts)
        }

        /** The last part of the address of a picture, without the kind of file. */
        private fun nameOf(picture: String) = picture.substringBefore('?').substringAfterLast('/').substringBeforeLast('.')

        /** The simple values of data that isn't of a known kind. */
        private fun factsOf(data: JSONObject?): List<Pair<String, String>> {
            val values = data?.let(::flatten).orEmpty().filter { (_, value) -> value.toString() !in NOTHING }
            return values.sortedBy { (key, _) -> !isIdentity(key) }.take(MAX_FACTS).map { (key, value) -> key to value.toString().take(MAX_NAME) }
        }

        /** Things in the game that have these keys in their data, or in something within it. */
        private class Kind(
            val title: String,
            val keys: List<String>,
            val name: String,
            val facts: (JSONObject) -> List<Pair<String, String>>,
        )

        private val KINDS = listOf(
            Kind(BUILDING, listOf("_buildingProps", "_lvl"), "_buildingProps.name", ::factsOfBuilding),
            Kind(Selectors.BAG_ITEM, listOf("configData", "gridIndex"), "configData.name") {
                it.facts("ID" to "configData.id", "类型" to "configData.type", "格子" to "gridIndex")
            },
            Kind("城市", listOf("cityName", "countryId"), "cityName") {
                it.facts("ID" to "id", "国家" to "countryId", "类型" to "cityType", "等级" to "cityLevel", "相邻" to "nearCity")
            },
            Kind("单位", listOf("_unitData", "_health"), "_unitData.name") {
                it.facts("ID" to "_id", "类型" to "_type", "等级" to "_grade", "生命" to "_health", "生命上限" to "_maxHealth")
            },
            Kind("活动图标", listOf("tip", "flag", "minRoleLv"), "tip") {
                it.facts("ID" to "id", "开始" to "start", "结束" to "end", "编号" to "flag")
            },
            Kind("每日任务", listOf("taskName", "activeValue"), "taskName") {
                it.facts("ID" to "id", "次数" to "param", "活跃值" to "activeValue", "条件" to "condition")
            },
            Kind("活跃奖励", listOf("active", "rewardData"), "active") {
                it.facts("ID" to "id", "所需活跃度" to "active", "金属" to "rewardData.metal", "石油" to "rewardData.oil")
            },
        )

        private fun factsOfBuilding(data: JSONObject): List<Pair<String, String>> {
            val facts = data.facts("ID" to "_id", "类型" to "_type", "等级" to "_lvl").toMutableList()
            data.at("_buildingProps.type")?.let { facts += "用途" to (BUILDING_TYPES[it.toString()] ?: it.toString()) }
            facts += "生命" to "${data.at("_hp")}/${data.at("_hpMax")}"
            val capacity = data.at("_buildingProps.capacity.${data.optInt("_lvl") - 1}")
            if (data.optInt("_stored") > 0 || capacity != null) facts += "储量" to listOfNotNull(data.at("_stored"), capacity).joinToString("/")
            val countdowns = listOf("建造" to "_countdownBuild", "升级" to "_countdownUpgrade", "重建" to "_countdownRebuild")
            for ((name, key) in countdowns) if (data.optInt(key) > 0) facts += "${name}剩余" to duration(data.optInt(key))
            return facts
        }

        private val BUILDING_TYPES = mapOf(
            "resource" to "资源", "storage" to "仓库", "tower" to "防御", "wall" to "围墙", "trap" to "陷阱", "special" to "功能",
            "production-land" to "生产", "loot" to "可拾取",
        )

        /** Buttons that only have their name in a picture. */
        private val BUTTONS = mapOf(
            "bHero" to "英雄", "bWar" to "战争学院", "bCountry" to "国家", "bGuild" to "公会", "bAdmiral" to "将领", "bAdviser" to "参谋",
            "bArtillery" to "远程部队", "bBag" to "背包", "bEquip" to "装备", "bBuilding" to "建造", "bWeapon" to "配件中心",
            "bPVEBattle" to "军备研究", "bPVE" to "征战", "bMap" to "间谍卫星", "bPVEBoss" to "世界废墟",
        )

        private fun duration(seconds: Int) = "%d:%02d:%02d".format(seconds / 3_600, seconds / 60 % 60, seconds % 60)

        /** The data itself or something within it that has all of these keys. */
        private fun find(data: JSONObject, keys: List<String>, depth: Int = MAX_DEPTH): JSONObject? {
            if (keys.all { !data.isNull(it) }) return data
            if (depth == 0) return null
            return data.keys().asSequence().firstNotNullOfOrNull { key -> data.optJSONObject(key)?.let { find(it, keys, depth - 1) } }
        }

        private fun JSONObject.facts(vararg keys: Pair<String, String>) = keys.mapNotNull { (name, key) ->
            val value = at(key)?.let { if (it is JSONArray) it.items<Any>().joinToString() else it.toString() }
            if (value.isNullOrEmpty()) null else name to value
        }

        /** A value within others, such as `a.b.0`. */
        private fun JSONObject.at(path: String): Any? = path.split('.').fold(this as Any?) { value, key ->
            when (value) {
                is JSONObject -> value.opt(key)
                is JSONArray -> value.opt(key.toIntOrNull() ?: -1)
                else -> null
            }
        }.takeIf { it != JSONObject.NULL }

        /** The simple values with names that stay the same, along with those of the objects within. */
        private fun flatten(data: JSONObject, prefix: String = "", depth: Int = MAX_DEPTH): List<Pair<String, Any>> =
            data.keys().asSequence().filter { it.matches(READABLE) }.flatMap { key ->
                when (val value = data.get(key)) {
                    JSONObject.NULL -> emptyList()
                    is JSONObject -> if (depth > 0) flatten(value, "$prefix$key.", depth - 1) else emptyList()
                    is JSONArray -> emptyList()
                    // These stand for whole objects
                    is String -> if (value.startsWith("<") || '\n' in value) emptyList() else listOf("$prefix$key" to value)
                    else -> listOf("$prefix$key" to value)
                }
            }.toList()

        /** Whether a value is what something can be told apart by, rather than its state. */
        private fun isIdentity(key: String) = key.substringAfterLast('.').trim('_').lowercase() in listOf("id", "type", "name")

        private fun conditionsOf(data: JSONObject) = flatten(data)
            .filter { (_, value) -> value.toString().length in 1..MAX_VALUE }
            .sortedBy { (key, value) -> if (isIdentity(key)) 0 else if (value.toString() !in NOTHING) 1 else 2 }
            .map { (key, value) -> "[$key=${quoteIfNecessary(value.toString())}]" }

        private fun quoteIfNecessary(value: String) =
            if (value.matches(Regex("[\\w\\p{L}$*./:%+-]+"))) value else "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

        private inline fun <reified T> JSONArray.items() = List(length()) { get(it) as T }

        /** Values that don't say much. */
        private val NOTHING = listOf("", "0", "false")

        /** What names look like that nobody has made unreadable. */
        private val READABLE = Regex("[\\w$]+")

        const val BUILDING = "建筑"
        const val PICTURE = "图片"

        /** How deep to look into the data. */
        private const val MAX_DEPTH = 3
        private const val MAX_FACTS = 6
        private const val MAX_NAME = 24
        private const val MAX_VALUE = 40
    }
}
