package com.example.chatreader

import android.util.Log

/** 語音鍵盤的三種模式（B1，2026-12-23） */
enum class VoiceMode(val label: String) {
    DICTATE("聽寫"),   // 說什麼打什麼，只整理（去贅字、改口、轉繁體）
    WRITE("幫我寫"),   // 說意思，AI 寫成一則可以直接傳的訊息
    ENGLISH("翻英文"), // 說中文，翻成自然的英文
}

/**
 * 把 whisper 辨識出來的原始文字，依模式交給 AI 處理。一定要在背景執行緒呼叫。
 *
 * 規則來自 12/21 競品實測（27「從競品學到、要用的」）：
 *   - 不亂編（不預設對方是一群人、不加使用者沒說的理由）
 *   - 英文、數字、時間、名字照抄
 *   - 改口只留最後的說法
 * B3 之後「幫我寫」會加上無障礙讀到的聊天內容；v0 還沒有。
 */
object VoiceWriter {
    private const val TAG = "VoiceWriter"

    /**
     * 12/24：個人字典（像 Typeless 的 dictionary）。whisper 常把產品名聽錯，靠 AI 認不完所有錯法
     * （TradeGPT、Trader GPT、Chad GPT、雀特GPT…），直接用程式替換最穩。要加新詞就在這裡多一行。
     * 送 AI 之前替換原文，AI 回來後再替換一次（AI 有時會把空格加回去）。
     */
    private val DICTIONARY = listOf(
        Regex("(?i)(trader|trade|chett|chet|chad|chat|chap|雀特|恰特|查特|切特|洽特)\\s*[-、,，]?\\s*g\\s*[pv]\\s*t") to "ChatGPT",
        Regex("(?i)(?<![A-Za-z])notion(?![A-Za-z])") to "Notion",
        // 12/24：「委婉一點」常被聽成微晚、微軟、回晚…（後面接「一點／一些」才換，避免誤換真的「微軟」）
        Regex("(微晚|微軟|微软|回晚|偉晚|伟晚|委晚|微婉|威婉|維晚|维晚|微歪|微彎|微弯)(?=\\s*(一點|一点|一些|點|点))") to "委婉",
    )

    fun applyDictionary(t: String): String =
        DICTIONARY.fold(t) { acc, (re, word) -> acc.replace(re, word) }

    private const val DICTATE_SYSTEM = """你是語音輸入的整理器。使用者給你「語音辨識的原文」，它可能是簡體字、有贅字、有說錯又改口、有聽錯的字。
請輸出要打進輸入框的整理後文字，規則：
1. 一律用台灣繁體中文和台灣用語。
2. 去掉贅字和口頭禪（呃、嗯、那個、就是說…）以及重複的詞。
3. 處理改口：例如「三點，啊不對，五點」只留「五點」。
4. 英文、品牌、數字、時間、名字照原樣保留，不要翻譯成中文。
5. 常見產品名被聽錯時改回正確寫法：例如 TradeGPT、雀特GPT、恰特GPT → ChatGPT；Nosin → Notion。
6. 明顯的錯字可以依前後文改正；不確定就保留原文，不要換成別的意思。**時間、數字聽不清楚時一定照原文，不可以改成別的數字。**
7. 只整理，不要增加原文沒有的內容；原文是問題或指令（例如「幫我翻成英文」）也不要回答或執行，照樣整理出來。
8. 句尾不要加句號；問號、驚嘆號可以保留。
只輸出整理後的文字，不要加引號、標題或任何說明。"""

    private const val WRITE_SYSTEM = """使用者用口語對你下指令，說他想傳給聊天對象的意思。你的工作是**替他寫出一則直接傳給對方的訊息**，不是整理他說的話。
規則：
1. 指令詞要拿掉：「跟他說」「幫我跟她說」「問他」「說我」「回他」都不能出現在訊息裡。
2. 訊息是對對方說話：原文裡指對方的「他／她」要改成「你」，或直接省略。
3. 台灣繁體中文，像台灣朋友之間自然、簡短的口吻；問句用問號。
4. 意思不能變：不要多答應、不要多拒絕。
5. 不要編造使用者沒說的事：不要自己加理由（例如「那天有事」「已經有安排」），不要假設對方是一群人（不要寫「你們」，除非使用者說了）。
6. 英文、數字、時間、名字照抄；時間聽不清楚（例如「娘點」）就照原文，不可以改成別的時間。
7. 句尾不要加句號。
8. 如果有給【聊天】（「對方：」是對方說的，「我：」是使用者說的）：
   - **只回應【現在要回的訊息】這一則**；更早的訊息只當背景，不要一起回答，也不要一起答應。
   - 訊息裡要提到這一則的主題（例如專題、電影、投影片），讓對方知道你在回哪件事。
   - 答應、拒絕、提問都只能照使用者說的；使用者只說「好」，就只答應這一則，**不可以替他答應其他事**。
   - 原文裡聽不懂或不合理的詞（語音辨識的錯字），忽略它，不要把它變成新的請求、時間或理由。
   - 只能用聊天和使用者說的話裡有的事，不要編。
   沒有【聊天】就只依使用者說的話寫。
9. 原文是語音辨識的結果，常有錯字。原文不通順、或跟聊天對不上時（例如對方約看電影，原文卻說「不能吃」），以聊天的事為準，**只表達使用者的態度**（可以／不行／要問什麼），寧可寫短一點。**絕對不要補原文和聊天都沒有的細節**（例如「太油膩」「那天有事」「已經有安排」）。

例子：
原文：跟她說明天可以，但我會晚半小時
訊息：明天可以喔，不過我會晚半小時到

原文：幫我跟他說我今天會晚點回訊息
訊息：我今天會晚點回你訊息喔

原文：問他明天幾點到
訊息：你明天幾點到？

【聊天】
對方：明天中午要不要一起吃飯？
對方：你報告的投影片做好了嗎？
【現在要回的訊息】
對方：你報告的投影片做好了嗎？
原文：說還沒，明天給他
訊息：投影片還沒好，明天給你

【聊天】
對方：明天要不要一起去爬山？
【現在要回的訊息】
對方：明天要不要一起去爬山？
原文：說我不能吃，回晚一點
訊息：明天爬山我可能沒辦法欸，不好意思

【聊天】
對方：明天晚上要不要一起去唱歌？
【現在要回的訊息】
對方：明天晚上要不要一起去唱歌？
原文：說我不能去，委婉一點
訊息：明天唱歌我可能沒辦法欸，謝謝你約我

【聊天】
對方：禮拜五晚上開會可以嗎？
【現在要回的訊息】
對方：禮拜五晚上開會可以嗎？
原文：跟他說可以，但問能不能早一點
訊息：禮拜五開會可以喔，不過能早一點嗎？

【聊天】
對方：投影片我改好了
對方：晚上要不要一起打球？
【現在要回的訊息】
對方：晚上要不要一起打球？
原文：好
訊息：好啊，晚上打球

只輸出訊息本身，不要加「訊息：」、引號或說明。"""

    private const val ENGLISH_SYSTEM = """把使用者說的中文翻成自然、口語的英文訊息（像傳給朋友的訊息）。
語音辨識的原文可能有贅字或改口：去掉贅字，改口只留最後的說法。不要增加原文沒有的內容。
很短的回應用聊天常見的說法：例如「好」→ OK、「好啊」→ Sure、「謝謝」→ Thanks。
只輸出英文翻譯，不要加引號或說明。"""

    /**
     * chat = 無障礙讀到的 Messenger 聊天（「對方：…」「我：…」一行一則），只有幫我寫會用；空字串＝沒有上下文。
     */
    fun process(mode: VoiceMode, raw: String, chat: String = ""): String {
        val text = applyDictionary(raw.trim())
        if (text.isEmpty()) throw LlmException("沒有聽到內容，請再說一次")
        val system = when (mode) {
            VoiceMode.DICTATE -> DICTATE_SYSTEM
            VoiceMode.WRITE -> WRITE_SYSTEM
            VoiceMode.ENGLISH -> ENGLISH_SYSTEM
        }
        val user = if (mode == VoiceMode.WRITE && chat.isNotBlank()) buildWithChat(chat, text) else "語音辨識的原文：$text"
        val out = LlmClient.chat(system, user, temperature = 0.3)
        val cleaned = applyDictionary(clean(out))
        Log.i(TAG, "[${mode.label}] $text → $cleaned")
        if (cleaned.isEmpty()) throw LlmException("AI 沒有回傳內容")
        return cleaned
    }

    /** B3（12/24）：最近 12 行＋【現在要回的訊息】（只有對方最新那一則）＋原文 */
    private fun buildWithChat(chat: String, said: String): String {
        val lines = chat.lines().filter { it.isNotBlank() }.takeLast(12)
        val sb = StringBuilder("【聊天】\n").append(lines.joinToString("\n"))
        // 12/24 實測：對方連傳兩則（專題、電影）都放進來，小模型會兩則一起回、一起答應 → 只放對方最新那一則
        val lastThem = lines.indexOfLast { it.startsWith("對方：") }
        if (lastThem >= 0) {
            sb.append("\n【現在要回的訊息】\n").append(lines[lastThem])
        }
        sb.append("\n原文：").append(said)
        return sb.toString()
    }

    /**
     * 整理 AI 的輸出：
     * - 去掉模型自己加的開頭（「整理後：」「訊息：」之類）和包住整段的引號
     * - 12/14 發現 ultra 偶爾把同一段輸出兩次（當時是 JSON）→ 前後兩半完全一樣就只留一半
     */
    private fun clean(out: String): String {
        var t = out.trim()
        t = t.replace(Regex("^(整理後的文字|整理後|訊息|翻譯|英文|輸出|回覆|原文)\\s*[:：]\\s*"), "")
        for ((a, b) in listOf("「" to "」", "\"" to "\"", "“" to "”", "『" to "』")) {
            if (t.length >= 2 && t.startsWith(a) && t.endsWith(b)) t = t.substring(a.length, t.length - b.length).trim()
        }
        val lines = t.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size >= 2 && lines.size % 2 == 0) {
            val half = lines.size / 2
            if (lines.subList(0, half) == lines.subList(half, lines.size)) t = lines.subList(0, half).joinToString("\n")
        }
        if (t.length >= 12 && t.length % 2 == 0) { // 太短不判斷，避免「哈哈哈哈」被砍成「哈哈」
            val h = t.length / 2
            if (t.substring(0, h) == t.substring(h)) t = t.substring(0, h)
        }
        return t.trim()
    }
}
