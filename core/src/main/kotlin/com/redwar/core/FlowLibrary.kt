package com.redwar.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Collator
import java.util.Locale

/**
 * All of the flows and presets. They are files in the program's own folder, where flows are in a folder for each group. The path of a flow
 * consists of its group and its name, such as `内置流程/每日签到`.
 *
 * The flows that come with the app are never changed themselves. If the player does so, a file with the same path takes their place
 * until it's deleted.
 */
class FlowLibrary(
    private val folder: File,
    /** The text of each flow that comes with the app, by its name, in library order. */
    private val builtIn: Map<String, String>,
) {
    private val flows = File(folder, "flows")
    private val presetFiles = File(folder, "presets")

    init {
        adoptOldFlows()
        keepOldDefault()
    }

    val groups: List<String>
        get() = listOf(BUILT_IN, OTHERS) + sorted(flows.listFiles(File::isDirectory).orEmpty().map { it.name } - setOf(BUILT_IN, OTHERS))

    /** The names of the flows in a group. */
    fun namesIn(group: String) = if (group == BUILT_IN) builtIn.keys.toList() else sorted(filesIn(File(flows, group)))

    private fun filesIn(folder: File) =
        folder.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(EXTENSION) }.map { it.name.removeSuffix(EXTENSION) }

    private fun sorted(names: List<String>) = names.sortedWith(Collator.getInstance(Locale.CHINA))

    val paths get() = groups.flatMap { group -> namesIn(group).map { "$group/$it" } }

    private fun fileOf(path: String): File {
        val (group, name) = path.split('/').takeIf { it.size == 2 } ?: throw IllegalArgumentException("流程名不正确")
        requireValid(group)
        requireValid(name)
        return File(File(flows, group), name + EXTENSION)
    }

    private fun requireValid(name: String) = require(isValid(name)) { "名称要有 1 到 40 个字，不能有 / \\ : * ? \" < > |" }

    operator fun contains(path: String) = isBuiltIn(path) || fileOf(path).isFile

    fun isBuiltIn(path: String) = groupOf(path) == BUILT_IN && nameOf(path) in builtIn

    /** Whether the player has changed a flow that comes with the app. */
    fun isChanged(path: String) = isBuiltIn(path) && fileOf(path).isFile

    /** Returns the text of a flow, or null if there's no such flow. */
    fun read(path: String): String? = fileOf(path).takeIf { it.isFile }?.readText() ?: if (isBuiltIn(path)) builtIn[nameOf(path)] else null

    /** Throws a [FlowYaml.Error] if there's a mistake in the file. */
    fun load(path: String) = read(path)?.let(FlowYaml::read)

    /** Only takes what can be read again. */
    fun save(path: String, text: String) {
        FlowYaml.read(text)
        val file = fileOf(path)
        // There's no need for a file that's the same as the original
        if (isBuiltIn(path) && text == builtIn[nameOf(path)]) file.delete() else write(file, text)
    }

    /** Goes back to the flow that comes with the app. */
    fun restore(path: String) {
        require(isBuiltIn(path))
        fileOf(path).delete()
    }

    /** Leaves the flow as it was if something goes wrong. */
    private fun write(file: File, text: String) {
        file.parentFile!!.mkdirs()
        val copy = File(file.path + ".tmp")
        copy.writeText(text)
        Files.move(copy.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** A path that isn't in use, with a name like this. */
    fun freePath(group: String, name: String): String {
        val base = name.filterNot { it.isISOControl() || it in FORBIDDEN }.trim().take(MAX_NAME - 4).trim().ifEmpty { "新流程" }
        return generateSequence(1) { it + 1 }.map { "$group/$base" + if (it == 1) "" else " $it" }.first { it !in this }
    }

    /** Gives a flow another name or group. Whatever has it by its path then has the new one. */
    fun move(path: String, newPath: String) {
        if (path == newPath) return
        require(!isBuiltIn(path)) { "内置流程不能改名或移动，可以复制一份" }
        val target = fileOf(newPath)
        require(groupOf(newPath) != BUILT_IN) { "不能移到内置流程里" }
        require(newPath !in this) { "“${groupOf(newPath)}”里已经有“${nameOf(newPath)}”了" }
        target.parentFile!!.mkdirs()
        if (!fileOf(path).renameTo(target)) throw IOException("改名失败")
        replaceUses(path, newPath)
    }

    fun delete(path: String) {
        if (!fileOf(path).delete()) throw IOException("删除失败")
        for (name in presets) {
            val preset = loadPreset(name)
            if (preset.items.removeAll { it.flow == path }) savePreset(name, preset)
        }
    }

    private fun replaceUses(path: String, newPath: String) {
        for (name in presets) {
            val preset = loadPreset(name)
            val items = preset.items.filter { it.flow == path }.onEach { it.flow = newPath }
            if (items.isNotEmpty()) savePreset(name, preset)
        }
        for (other in callersOf(path)) {
            val flow = load(other)!!
            flow.allSteps.filter { it.action == Action.CALL && it.text() == path }.forEach { it.values[Action.CALL.word] = newPath }
            save(other, FlowYaml.write(flow))
        }
    }

    /** The flows that call another one. Those that can't be read any more don't count. */
    fun callersOf(path: String) = paths.filter { other ->
        val text = read(other).orEmpty()
        path in text && try {
            FlowYaml.read(text).allSteps.any { it.action == Action.CALL && it.text() == path }
        } catch (_: FlowYaml.Error) {
            false
        }
    }

    fun addGroup(name: String) {
        requireValid(name)
        require(name !in groups) { "已经有这个分组了" }
        if (!File(flows, name).mkdirs()) throw IOException("无法创建分组")
    }

    fun renameGroup(name: String, newName: String) {
        require(name != BUILT_IN && name != OTHERS) { "默认分组不能改名" }
        if (name == newName) return
        addGroup(newName)
        moveAll(name, newName)
    }

    /** Its flows aren't lost, but go to [OTHERS]. */
    fun deleteGroup(name: String) {
        require(name != BUILT_IN && name != OTHERS) { "默认分组不能删除" }
        moveAll(name, OTHERS)
    }

    private fun moveAll(group: String, newGroup: String) {
        for (name in namesIn(group)) move("$group/$name", freePath(newGroup, name))
        File(flows, group).deleteRecursively()
    }

    /** The names of all presets. The first one is always there. */
    val presets get() = listOf(DEFAULT) + sorted(filesIn(presetFiles) - DEFAULT)

    private fun presetFile(name: String): File {
        requireValid(name)
        return if (name == DEFAULT) File(folder, "default_preset$EXTENSION") else File(presetFiles, name + EXTENSION)
    }

    /** Daily and weekly rewards depend on what has already been done, including optional resource collection.
     * Keep MultiWar's four final claims together even when new activities are appended to the library. */
    private fun defaultPreset(saved: Preset): Preset {
        val choices = saved.items.associateBy { it.flow }
        val activities = builtIn.keys - NOT_HARVESTED - FINAL_CLAIMS
        val order = activities + FINAL_CLAIMS.filter { it in builtIn }
        val items = order.mapTo(mutableListOf()) { flow -> choices["$BUILT_IN/$flow"] ?: usualItem(flow) }
        return Preset(items, intervalMillis = 500L)
    }

    /** The default preset the way it is before the player changes something about it. */
    fun usualDefault() = defaultPreset(Preset())

    /** What the default preset does with one of the flows that come with the app. */
    fun usualItem(flow: String) = Preset.Item("$BUILT_IN/$flow", flow !in EXTRAS, DEFAULT_ARGS[flow].orEmpty().toMutableMap())

    /** The default one always has the same flows. Only what was chosen for them is in its file. */
    fun loadPreset(name: String): Preset {
        val text = presetFile(name).takeIf { it.isFile }?.readText()
        val saved = try {
            text?.let(FlowYaml::readPreset) ?: Preset()
        } catch (_: FlowYaml.Error) {
            Preset()
        }
        return if (name == DEFAULT) defaultPreset(saved) else saved
    }

    fun savePreset(name: String, preset: Preset) = write(presetFile(name), FlowYaml.write(preset))

    fun addPreset(name: String, preset: Preset) {
        requireValid(name)
        require(name !in presets) { "已经有这个预设了" }
        savePreset(name, preset)
    }

    fun renamePreset(name: String, newName: String) {
        if (name == newName) return
        require(name != DEFAULT) { "默认预设不能改名" }
        addPreset(newName, loadPreset(name))
        deletePreset(name)
    }

    fun deletePreset(name: String) {
        require(name != DEFAULT) { "默认预设不能删除" }
        if (!presetFile(name).delete()) throw IOException("删除失败")
    }

    /** Version 2.3-beta1 had all flows in one folder, and a language of its own for them. */
    private fun adoptOldFlows() {
        for (file in flows.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(OldFlow.EXTENSION) }) {
            val flow = OldFlow.convert(file.readText()) { name -> builtIn[name]?.let(FlowYaml::read) }
            write(fileOf(freePath(OTHERS, file.name.removeSuffix(OldFlow.EXTENSION))), FlowYaml.write(flow))
            file.delete()
        }
        // These no longer come with the app
        for (name in filesIn(File(flows, BUILT_IN)) - builtIn.keys) {
            fileOf("$BUILT_IN/$name").renameTo(fileOf(freePath(OTHERS, name)).apply { parentFile!!.mkdirs() })
        }
    }

    /** Until version 2.3, the default preset had another order and other choices. What the player had made of that is a preset of its own now. */
    private fun keepOldDefault() {
        val old = File(presetFiles, DEFAULT + EXTENSION)
        if (old.isFile) old.renameTo(generateSequence(1) { it + 1 }.map { presetFile(OLD_DEFAULT + if (it == 1) "" else " $it") }.first { !it.exists() })
    }

    companion object {
        /** With the flows that come with the program, which are a part of this module. */
        fun open(folder: File) = FlowLibrary(folder, BUILT_IN_FILES.mapValues { (_, file) ->
            FlowText.decode(FlowLibrary::class.java.getResourceAsStream("/flows/$file.yaml")!!)
        })

        const val BUILT_IN = "内置流程"
        const val OTHERS = "未分类流程"
        const val DEFAULT = "默认预设"
        const val OLD_DEFAULT = "以前的默认预设"
        const val EXTENSION = ".yaml"
        private const val MAX_NAME = 40
        private const val FORBIDDEN = "/\\:*?\"<>|"

        fun groupOf(path: String) = path.substringBefore('/')
        fun nameOf(path: String) = path.substringAfter('/')

        fun isValid(name: String) = name.length in 1..MAX_NAME && name == name.trim() && !name.startsWith(".") &&
            name.none { it.isISOControl() || it in FORBIDDEN }

        /** MultiWar's presupposition.cpp ends with these four, in this order. */
        private val FINAL_CLAIMS = listOf("每日任务", "周任务", "公会领奖", "公会建筑")

        /** Library order. In the default preset all activities precede FINAL_CLAIMS. */
        val BUILT_IN_FILES = mapOf(
            "争霸战" to "arena", "剿灭将领" to "general_hunt", "军备合成" to "fragments", "公会战役" to "guild_campaign", "国家战争" to "country_war",
            "征战" to "expedition", "英雄中心" to "heroes", "战争学院" to "academy", "国家宝箱" to "chests", "将领抽奖" to "generals",
            "参谋抽奖" to "advisers", "火炮抽奖" to "agents", "配件抽奖" to "parts", "军备抽奖" to "armament", "每日签到" to "sign_in",
            "矿区争夺" to "mines", "月卡领取" to "month_card", "其它活动" to "activities", "每日任务" to "daily", "周任务" to "weekly",
            "公会领奖" to "guild", "公会建筑" to "guild_building", "收取资源" to "resources", "VIP礼包" to "vip_gifts",
            "拨款成就建筑" to "funding",
        )

        /** The ones that the preset in MultiWar doesn't have. */
        val EXTRAS = setOf("公会战役", "收取资源", "VIP礼包")

        /** These spend something instead of collecting it. The default preset doesn't have them, so they are only run on their own. */
        val NOT_HARVESTED = setOf("拨款成就建筑")

        /**
         * What the default preset has chosen for their parameters, because MultiWar does the same. On its own, a flow doesn't take anything
         * that costs something unless the player wants it to. The reward for logging in has action points, which the war needs in the evening.
         */
        val DEFAULT_ARGS = mapOf(
            "剿灭将领" to mapOf("用刷新令" to Param.ON),
            "英雄中心" to mapOf("英雄训练" to Param.ON),
            "战争学院" to mapOf(
                "占领空演习场" to Param.ON, "坦克改装" to Param.ON, "坦克改装.项目" to "履带", "坦克干扰" to Param.ON, "坦克干扰.项目" to "履带",
            ),
            "每日签到" to mapOf("连续登录奖励" to Param.OFF),
            "其它活动" to mapOf("论军功兑好礼" to Param.ON),
            "公会领奖" to mapOf("公会战奖励和报名" to Param.ON),
        )
    }
}
