/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.data.mappings

import dev.patrickgold.florisboard.dictate.FinalFullStop
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class DictateMappingsCjkTest : FunSpec({

    test("CJK triggers match inside continuous Chinese text even when wholeWord is true") {
        val mappings = DictateMappings(
            listOf(
                DictateMappings.Mapping(from = "我的邮箱", to = "me@example.com", wholeWord = true),
                DictateMappings.Mapping(from = "开源项目", to = "OpenWhispr", wholeWord = true),
            ),
        )
        mappings.apply("请发到我的邮箱谢谢") shouldBe "请发到me@example.com谢谢"
        mappings.apply("这个开源项目很好用") shouldBe "这个OpenWhispr很好用"
    }

    test("mixed CJK and English phrases match adjacent scripts without breaking English word boundaries") {
        val mappings = DictateMappings(
            listOf(
                DictateMappings.Mapping(from = "cat", to = "dog", wholeWord = true),
                DictateMappings.Mapping(from = "Chrome", to = "Google Chrome", wholeWord = true),
                DictateMappings.Mapping(from = "打开Chrome", to = "launch browser", wholeWord = true),
            ),
        )
        mappings.apply("category") shouldBe "category"
        mappings.apply("请用Chrome浏览器") shouldBe "请用Google Chrome浏览器"
        // Longest trigger wins over shorter prefix/suffix.
        mappings.apply("现在打开Chrome吧") shouldBe "现在launch browser吧"
    }

    test("single-pass replacement never re-expands replaced text") {
        val mappings = DictateMappings(
            listOf(
                DictateMappings.Mapping(from = "foo", to = "foo bar", wholeWord = true),
                DictateMappings.Mapping(from = "bar", to = "baz", wholeWord = true),
            ),
        )
        mappings.apply("foo") shouldBe "foo bar"
    }

    test("FinalFullStop allowMultiSentence removes trailing stop from multi-sentence dictations while keeping abbreviations") {
        FinalFullStop.drop("你好。买豆腐。", allowMultiSentence = true) shouldBe "你好。买豆腐"
        FinalFullStop.drop("I'm late. The train is delayed.", allowMultiSentence = true) shouldBe "I'm late. The train is delayed"
        FinalFullStop.drop("你好。买豆腐...", allowMultiSentence = true) shouldBe "你好。买豆腐..."
        FinalFullStop.drop("See Dr.", allowMultiSentence = true) shouldBe "See Dr."
        FinalFullStop.drop("He has a Ph.D.", allowMultiSentence = true) shouldBe "He has a Ph.D."
        FinalFullStop.drop("真的吗？", allowMultiSentence = true) shouldBe "真的吗？"
    }
})
