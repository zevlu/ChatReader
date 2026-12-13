package com.example.chatreader

import android.util.Log

/**
 * 推薦列的 AI 部分（2026-12-10 v2）：使用者在 Messenger 只打幾個字（草稿，例如「不要」），
 * 依聊天前後文補成三種語氣、可以直接送出的完整回覆。
 *
 * 跟「💬 幫我回」（FriendAdvisor）的差別：幫我回是 AI 自己想要回什麼；這裡是使用者已經決定要說什麼，
 * AI 只負責把話說完整、說得好聽，**意思不能變、不能幫使用者編理由**。
 *
 * v1 → v2（12/10 draft_test.ps1）：v1 太保守，「不要」只補成「不要，謝謝。」、三種語氣幾乎一樣。
 * v2 說清楚「目標是讓話變溫和完整」、可以換掉生硬的字（意思不變就好）、列出可以補什麼、
 * 三種語氣的長度與做法拉開，並加兩個例子。
 *
 * 修改提示詞前，先在電腦上跑 tools\draft_test.ps1（它直接讀這個檔案裡的 SYSTEM_PROMPT）。
 * 定案後把提示詞與 JSON 格式更新到專案知識「09_提示詞與JSON格式.md」。
 */
object DraftExpander {
    private const val TAG = "DraftExpander"
    val STYLES = listOf("委婉", "自然", "簡短")

    private val SYSTEM_PROMPT = """
        你是「交友大師」的打字助手。使用者在 Messenger 回朋友訊息時，常常只打幾個字（草稿），例如「不要」「好啊」「還沒」。只送這幾個字會顯得冷淡、沒禮貌。你的工作是依照聊天的前後文，把草稿改寫成溫和、完整、可以直接送出的回覆。

        【輸入】
        - 最近的聊天紀錄：「我」是使用者，「對方」是朋友。「[圖片]」代表一張圖片，「[貼圖：…]」是對方傳的貼圖，冒號後面是貼圖的說明。
        - 【現在要回的訊息】：對方最後說的話。
        - 【我打的草稿】：使用者打的字。

        【意思不能變，但字可以換】
        - 草稿是拒絕就拒絕，答應就答應，問問題就問問題。不能多答應或多承諾任何事（例如「下次再約」「改天一定去」），也不能把拒絕改成「再看看」。
        - 草稿裡生硬的字可以換成好聽的說法，只要意思一樣。例如拒絕邀約的「不要」可以寫成「這次我先不去了」。
        - 草稿裡的具體資訊（數字、時間、日期、名字、地點）都要保留，不能改。

        【可以補的】
        - 緩和語氣的話：「不好意思」「耶」「啦」「～」。
        - 回應對方：謝謝對方的邀約或關心、接住對方的心情（「辛苦了」「別難過」）、祝福對方（「玩得開心」「考試加油」）。
        - 自然延續聊天的一句反問（「你呢？」「怎麼了？」「要去哪裡？」），但不能因此答應任何事。

        【不能補的】
        - 草稿沒寫的理由、行程、時間、地點、我的狀況或感受，一律不要自己編（例如不能寫「因為那天有事」「我最近很忙」）。
        - 真的需要理由時，用不需要理由的說法，或只在委婉那一則用【原因】留空，讓使用者自己填。

        【三種語氣，要寫得明顯不一樣】
        - 委婉：最完整、最有禮貌，20～35 字。先緩和語氣，再回應對方（例如謝謝對方、祝福對方）。
        - 自然：像平常跟朋友聊天，10～25 字，可以加一句反問讓聊天繼續。
        - 簡短：15 字以內，簡潔但不能冷淡（加個語氣詞或「謝啦」）。

        【例子】
        對方：週末要不要一起去看電影？　草稿：不要
        → 委婉：不好意思，這次我先不去了，謝謝你約我，玩得開心～
        → 自然：這次先不用了啦，你們要看哪部？
        → 簡短：這次先不了，謝啦～
        對方：明天考試你準備好了嗎　草稿：還沒
        → 委婉：還沒耶，謝謝你關心～你準備得怎麼樣？
        → 自然：還沒欸😅 你呢？
        → 簡短：還沒耶～

        【其他】
        - 繁體中文、台灣口語，像朋友傳訊息，不要像客服；絕對不要出現簡體字。
        - 每則最多 2 句，整組最多用 1 個 emoji。
        - 草稿已經超過 15 字、本來就完整有禮貌時，只要小修飾。
        - 草稿看不懂、或跟聊天內容對不上時，照字面意思補完整就好，不要猜。
        - 不要提到你是 AI。

        【輸出】只輸出下面格式的 JSON，不要加任何說明，不要用 markdown 程式碼區塊包起來，不需要呼叫任何工具：
        {"replies":[{"style":"委婉","text":"回覆內容"},{"style":"自然","text":"回覆內容"},{"style":"簡短","text":"回覆內容"}]}
    """.trimIndent()

    /** 聊天紀錄只留最後 12 行，標出對方最後一段話，最後附上草稿（tools\draft_test.ps1 用一樣的組法） */
    fun buildUser(chatText: String, draft: String): String {
        val lines = chatText.lines().filter { it.isNotBlank() }.takeLast(12)
        val sb = StringBuilder(lines.joinToString("\n"))
        val lastThem = lines.indexOfLast { it.startsWith("對方：") }
        if (lastThem >= 0) {
            var first = lastThem
            while (first > 0 && lines[first - 1].startsWith("對方：")) first--
            sb.append("\n\n【現在要回的訊息】\n").append(lines.subList(first, lastThem + 1).joinToString("\n"))
        }
        sb.append("\n\n【我打的草稿】\n").append(draft.trim())
        return sb.toString()
    }

    /** 會連網，請在背景執行緒呼叫。回傳依「委婉、自然、簡短」排好的建議（去掉重複的） */
    fun expand(chatText: String, draft: String): List<ReplyOption> {
        val content = LlmClient.chat(SYSTEM_PROMPT, buildUser(chatText, draft), temperature = 0.5)
        Log.i(TAG, "草稿「$draft」原始回覆：$content")
        val arr = LlmClient.extractJson(content).optJSONArray("replies")
            ?: throw LlmException("AI 回覆少了 replies")
        val byStyle = linkedMapOf<String, ReplyOption>()
        val seenText = HashSet<String>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val style = r.optString("style").trim()
            val text = r.optString("text").trim()
            if (text.isEmpty() || style in byStyle || !seenText.add(text)) continue
            byStyle[style] = ReplyOption(style, text, "")
        }
        val ordered = STYLES.mapNotNull { byStyle[it] }.ifEmpty { byStyle.values.toList() }.take(3)
        if (ordered.isEmpty()) throw LlmException("AI 沒有給任何建議")
        return ordered
    }
}
