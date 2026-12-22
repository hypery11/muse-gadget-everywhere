package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Test

class TwoToneTest {
    private fun check(expected: String, a: String, b: String) {
        assertEquals(expected, TwoTone.join(a, b))
        assertEquals("where \"$b\" starts in \"$expected\"", expected.length - b.length, TwoTone.accentStart(a, b))
    }

    @Test fun englishKeepsTheSpace() {
        check("Pair this device", "Pair this", "device")
        check("Open-source licenses", "Open-source", "licenses")
        check("Call Muse", "Call", "Muse")
        check("Settings ", "Settings", "")                    // a title without a second part, as before
        check("Muse Gadget \nEverywhere", "Muse Gadget", "\nEverywhere")
        assertEquals(10, TwoTone.accentStart("Pair this", "device"))
    }

    @Test fun chineseHasNoSpace() {
        check("配對這台裝置", "配對這台", "裝置")
        check("開放原始碼授權", "開放原始碼", "授權")
        check("通話：裝置", "通話：", "裝置")                  // full-width punctuation
        check("𠀀字", "𠀀", "字")                              // a Han character outside the BMP
        assertEquals(4, TwoTone.accentStart("配對這台", "裝置"))
    }

    @Test fun japaneseHasNoSpace() {
        check("このデバイスをペア設定", "このデバイスを", "ペア設定")
        check("オープンソースライセンス", "オープンソース", "ライセンス")
        check("サーバーのテスト", "サーバー", "のテスト")          // ends in the long-vowel mark
        check("ｱｲｳｴｵ", "ｱｲｳ", "ｴｵ")                         // half-width katakana
    }

    @Test fun chineseOrJapaneseNextToLatinKeepsTheSpace() {
        check("撥給 Muse", "撥給", "Muse")
        check("Muse に電話", "Muse", "に電話")
        check("Muse 待機畫面", "Muse", "待機畫面")
        check("設定 ", "設定", "")                          // no second part: as in English
        assertEquals(3, TwoTone.accentStart("撥給", "Muse"))
    }
}
