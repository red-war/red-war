package com.redwar.core

/**
 * Things to do in the game that would take a flow too many steps, or that can't be said with selectors at all. They are a part of the
 * app, and flows use them like a single step:
 *
 * ```yaml
 * - 功能: 打完战斗
 *   参数: {跳过: 开}
 *   存为: 结果
 * ```
 *
 * This only describes them. [Stage] is what does them.
 */
enum class GameFunction(
    val word: String,
    val about: String,
    /** What the step can remember, if anything. */
    val result: String,
    vararg val params: Param,
) {
    USE_ITEM(
        "使用物品", "打开背包，使用一种物品。只认编号，不够时有几个用几个。要先在基地里",
        "用掉了几个",
        Param("物品", Param.Type.ITEM, about = "点一下，就可以从背包里选"),
        Param("数量", Param.Type.NUMBER, "1", min = 1, max = 100_000, about = "要全部用掉时，写一个很大的数"),
        Param("自选", Param.Type.ITEM, about = "只有自选包才要填：打开时选里面的哪一样"),
    ),
    COUNT_ITEM(
        "数物品", "打开背包，看一种物品有几个。要先在基地里",
        "有几个，没有就是 0",
        Param("物品", Param.Type.ITEM, about = "点一下，就可以从背包里选"),
    ),
    REFILL(
        "补充资源", "用背包里各种面额的金属卡、石油卡，把仓库补到够用。仓库装不下的面额不会用。要先在基地里",
        "用了几张卡，本来就够时是 0",
        Param("资源", Param.Type.CHOICES, "金属、石油", options = Resource.entries.associate { it.word to it.word }),
        Param("至少", Param.Type.NUMBER, "1000000", min = 1, max = 2_000_000_000, about = "选中的仓库里，每一种都要有这么多"),
        Param("多备几份", Param.Type.SWITCH, Param.OFF, about = "仓库装得下时，一次补到上面这个数的几倍，免得来回跑"),
        Param("打开组合包", Param.Type.SWITCH, Param.ON, about = "卡不够时，打开“X万金属和石油”，里面两种卡都有"),
    ),
    STORAGE(
        "看仓库", "看金属或石油的仓库还能装多少。会把鼠标移到上面的数字上，不会点",
        "还能装多少，满了就是 0",
        Param("资源", Param.Type.CHOICE, "金属", options = mapOf("金属" to "金属", "石油" to "石油")),
    ),
    FIGHT(
        "打完战斗", "刚点了攻击、扫荡之后用。等战斗打完，关掉结算窗口，直到可以继续操作。没有打起来时会说明原因",
        "胜利 或 失败。结算窗口里有要留意的东西时是 找到",
        Param("跳过", Param.Type.SWITCH, Param.ON, about = "自动点“跳过”，不看战斗过程"),
        Param("最多等", Param.Type.NUMBER, "300", min = 10, max = 900, about = "几秒内没打完就算失败"),
        Param("留意", Param.Type.TEXT, "", about = "结算窗口里要留意的东西，写选择器，例如掉落的碎片"),
    ),
    NEIGHBOR(
        "找相邻城市", "在世界地图上，找出和当前所在城市相邻的城市",
        "城市编号，后面可以写 #city\${名字}",
        Param("城市", Param.Type.TEXT, "魔多军团", about = "城市名，或者名字里的几个字"),
    ),
    GARRISON(
        "找驻扎城市", "在世界地图上，找一座紧挨着某座城市、又属于自己国家的城市，可以先移动过去。离得最近的优先",
        "城市编号。已经在旁边时，就是现在的城市",
        Param("城市", Param.Type.TEXT, "魔多军团", about = "要打的城市，写城市名或者名字里的几个字"),
    ),
    GENERAL(
        "挑选将领", "在剿灭将领窗口里，从现在的三个将领中挑一个。勾选的里面，排在前面的优先",
        "第几个：1、2 或 3",
        Param("将领", Param.Type.CHOICES, options = GENERALS, default = Param.join(GENERALS.keys)),
    ),
    RANDOM(
        "随机数", "随便选一个数字，例如从列表里随机挑一行",
        "选中的数字",
        Param("从", Param.Type.NUMBER, "1", min = 0, max = 1_000),
        Param("到", Param.Type.NUMBER, "10", min = 0, max = 1_000),
    ),
    HURRY(
        "战斗加速", "从这一步起到流程结束，打完一场只冷却 1 秒，不用等十几秒",
        "",
        Param("战斗", Param.Type.CHOICES, options = COOLDOWNS, default = Param.join(COOLDOWNS.keys)),
    );

    /** What it's about, which has to be chosen first. */
    val item get() = params.firstOrNull()?.takeIf { it.type == Param.Type.ITEM }

    /** The parameters in the form that everything about them expects. */
    val signature get() = Flow(about, params = params.toMutableList())

    companion object {
        fun of(word: String) = entries.find { it.word == word }
    }
}

/**
 * What has a cooldown between its battles, along with the key of a message that the game has in the same function. All names in its code are
 * different in each version, but not these.
 */
val COOLDOWNS = mapOf("征战" to "pve_netSlow", "争霸战" to "pvp_m_cd")

/** The kinds of generals to hunt, along with the numbers of their pictures. */
val GENERALS = mapOf("紫元" to "9", "紫帜" to "6", "紫番" to "3", "蓝元" to "8", "蓝帜" to "5", "蓝番" to "2", "绿元" to "7", "绿帜" to "4", "绿番" to "1")
