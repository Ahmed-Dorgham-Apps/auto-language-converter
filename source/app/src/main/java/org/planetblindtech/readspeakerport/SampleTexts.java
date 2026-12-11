package org.planetblindtech.readspeakerport;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * One sample sentence per language, written in that language, naming the voice
 * and the language it speaks. Every string is stored as \\u escapes so the
 * source file stays pure ASCII and the bytes handed to the engine match the
 * voice pack's code page.
 */
final class SampleTexts {
    private static final String FALLBACK = "Hi, I am %1$s, a ReadSpeaker voice.";
    private static final Map<String, String> T = new HashMap<>();

    static {
        T.put("ar-AE", "\u0645\u0631\u062D\u0628\u064B\u0627\u060C \u0623\u0646\u0627 %1$s\u060C \u0635\u0648\u062A \u0639\u0631\u0628\u064A \u0645\u0646 ReadSpeaker.");
        T.put("bg-BG", "\u0417\u0434\u0440\u0430\u0432\u0435\u0439\u0442\u0435, \u0430\u0437 \u0441\u044A\u043C %1$s, \u0431\u044A\u043B\u0433\u0430\u0440\u0441\u043A\u0438 \u0433\u043B\u0430\u0441 \u043E\u0442 ReadSpeaker.");
        T.put("bn-IN", "\u09A8\u09AE\u09B8\u09CD\u0995\u09BE\u09B0, \u0986\u09AE\u09BF %1$s, ReadSpeaker-\u098F\u09B0 \u098F\u0995\u099F\u09BF \u09AC\u09BE\u0982\u09B2\u09BE \u0995\u09A3\u09CD\u09A0.");
        T.put("cs-CZ", "Dobr\u00FD den, jsem %1$s, \u010Desk\u00FD hlas od ReadSpeaker.");
        T.put("cy-GB", "Helo, fi yw %1$s, llais Cymraeg gan ReadSpeaker.");
        T.put("da-DK", "Hej, jeg er %1$s, en dansk stemme fra ReadSpeaker.");
        T.put("de-DE", "Hallo, ich bin %1$s, eine deutsche Stimme von ReadSpeaker.");
        T.put("el-GR", "\u0393\u03B5\u03B9\u03B1 \u03C3\u03B1\u03C2, \u03B5\u03AF\u03BC\u03B1\u03B9 %1$s, \u03BC\u03B9\u03B1 \u03B5\u03BB\u03BB\u03B7\u03BD\u03B9\u03BA\u03AE \u03C6\u03C9\u03BD\u03AE \u03B1\u03C0\u03CC \u03C4\u03B7 ReadSpeaker.");
        T.put("en-AU", "Hi, I am %1$s, an Australian English voice from ReadSpeaker.");
        T.put("en-GB", "Hi, I am %1$s, a British English voice from ReadSpeaker.");
        T.put("en-IE", "Hi, I am %1$s, an Irish English voice from ReadSpeaker.");
        T.put("en-IN", "Hi, I am %1$s, an Indian English voice from ReadSpeaker.");
        T.put("en-NZ", "Hi, I am %1$s, a New Zealand English voice from ReadSpeaker.");
        T.put("en-US", "Hi, I am %1$s, an American English voice from ReadSpeaker.");
        T.put("en-ZA", "Hi, I am %1$s, a South African English voice from ReadSpeaker.");
        T.put("es-419", "Hola, soy %1$s, una voz en espa\u00F1ol latinoamericano de ReadSpeaker.");
        T.put("es-AR", "Hola, soy %1$s, una voz en espa\u00F1ol de Argentina de ReadSpeaker.");
        T.put("es-ES", "Hola, soy %1$s, una voz en espa\u00F1ol de Espa\u00F1a de ReadSpeaker.");
        T.put("es-MX", "Hola, soy %1$s, una voz en espa\u00F1ol de M\u00E9xico de ReadSpeaker.");
        T.put("fi-FI", "Hei, olen %1$s, suomalainen \u00E4\u00E4ni ReadSpeakerilta.");
        T.put("fr-BE", "Bonjour, je suis %1$s, une voix en fran\u00E7ais de Belgique de ReadSpeaker.");
        T.put("fr-CA", "Bonjour, je suis %1$s, une voix en fran\u00E7ais du Canada de ReadSpeaker.");
        T.put("fr-FR", "Bonjour, je suis %1$s, une voix en fran\u00E7ais de France de ReadSpeaker.");
        T.put("ga-IE", "Dia duit, is mise %1$s, guth Gaeilge o ReadSpeaker.");
        T.put("hi-IN", "\u0928\u092E\u0938\u094D\u0924\u0947, \u092E\u0948\u0902 %1$s \u0939\u0942\u0901, ReadSpeaker \u0915\u0940 \u090F\u0915 \u0939\u093F\u0928\u094D\u0926\u0940 \u0906\u0935\u093E\u091C\u093C.");
        T.put("hr-HR", "Pozdrav, ja sam %1$s, hrvatski glas tvrtke ReadSpeaker.");
        T.put("hu-HU", "Szia, %1$s vagyok, egy magyar hang a ReadSpeaker-t\u0151l.");
        T.put("id-ID", "Halo, saya %1$s, suara bahasa Indonesia dari ReadSpeaker.");
        T.put("is-IS", "Hall\u00F3, \u00E9g er %1$s, \u00EDslensk r\u00F6dd fr\u00E1 ReadSpeaker.");
        T.put("it-IT", "Ciao, sono %1$s, una voce italiana di ReadSpeaker.");
        T.put("ja-JP", "\u3053\u3093\u306B\u3061\u306F\u3001\u79C1\u306F%1$s\u3067\u3059\u3002ReadSpeaker\u306E\u65E5\u672C\u8A9E\u306E\u97F3\u58F0\u3067\u3059\u3002");
        T.put("ko-KR", "\uC548\uB155\uD558\uC138\uC694, \uC800\uB294 %1$s\uC785\uB2C8\uB2E4. ReadSpeaker\uC758 \uD55C\uAD6D\uC5B4 \uC74C\uC131\uC785\uB2C8\uB2E4.");
        T.put("nb-NO", "Hei, jeg er %1$s, en norsk stemme fra ReadSpeaker.");
        T.put("nl-BE", "Hallo, ik ben %1$s, een Vlaamse stem van ReadSpeaker.");
        T.put("nl-NL", "Hallo, ik ben %1$s, een Nederlandse stem van ReadSpeaker.");
        T.put("pl-PL", "Cze\u015B\u0107, jestem %1$s, polski g\u0142os od ReadSpeaker.");
        T.put("pt-BR", "Ol\u00E1, eu sou %1$s, uma voz em portugu\u00EAs do Brasil da ReadSpeaker.");
        T.put("pt-PT", "Ol\u00E1, eu sou %1$s, uma voz em portugu\u00EAs de Portugal da ReadSpeaker.");
        T.put("ro-RO", "Bun\u0103, eu sunt %1$s, o voce \u00EEn limba rom\u00E2n\u0103 de la ReadSpeaker.");
        T.put("ru-RU", "\u0417\u0434\u0440\u0430\u0432\u0441\u0442\u0432\u0443\u0439\u0442\u0435, \u044F %1$s, \u0440\u0443\u0441\u0441\u043A\u0438\u0439 \u0433\u043E\u043B\u043E\u0441 \u043E\u0442 ReadSpeaker.");
        T.put("sk-SK", "Dobr\u00FD de\u0148, som %1$s, slovensk\u00FD hlas od ReadSpeaker.");
        T.put("sl-SI", "Pozdravljeni, sem %1$s, slovenski glas podjetja ReadSpeaker.");
        T.put("sv-SE", "Hej, jag \u00E4r %1$s, en svensk r\u00F6st fr\u00E5n ReadSpeaker.");
        T.put("th-TH", "\u0E2A\u0E27\u0E31\u0E2A\u0E14\u0E35 \u0E09\u0E31\u0E19\u0E0A\u0E37\u0E48\u0E2D %1$s \u0E40\u0E1B\u0E47\u0E19\u0E40\u0E2A\u0E35\u0E22\u0E07\u0E20\u0E32\u0E29\u0E32\u0E44\u0E17\u0E22\u0E08\u0E32\u0E01 ReadSpeaker");
        T.put("tr-TR", "Merhaba, ben %1$s, ReadSpeaker'tan bir T\u00FCrk\u00E7e ses.");
        T.put("uk-UA", "\u0412\u0456\u0442\u0430\u044E, \u044F %1$s, \u0443\u043A\u0440\u0430\u0457\u043D\u0441\u044C\u043A\u0438\u0439 \u0433\u043E\u043B\u043E\u0441 \u0432\u0456\u0434 ReadSpeaker.");
        T.put("vi-VN", "Xin ch\u00E0o, t\u00F4i l\u00E0 %1$s, ti\u00EA\u0301ng Vi\u00EA\u0323t t\u01B0\u0300 ReadSpeaker.");
        T.put("zh-CN", "\u4F60\u597D\uFF0C\u6211\u662F%1$s\uFF0C\u4E00\u4E2A\u6765\u81EA ReadSpeaker \u7684\u666E\u901A\u8BDD\u8BED\u97F3\u3002");
        T.put("zh-HK", "\u4F60\u597D\uFF0C\u6211\u4FC2%1$s\uFF0C\u4E00\u500B\u569F\u81EA ReadSpeaker \u5605\u5EE3\u6771\u8A71\u8072\u97F3\u3002");
        T.put("zh-TW", "\u4F60\u597D\uFF0C\u6211\u662F%1$s\uFF0C\u4E00\u500B\u4F86\u81EA ReadSpeaker \u7684\u570B\u8A9E\u8A9E\u97F3\u3002");
    }

    private SampleTexts() {}

    static String forVoice(String locale, String voiceName) {
        String template = locale == null ? null : T.get(locale);
        if (template == null) template = FALLBACK;
        return String.format(Locale.ROOT, template, voiceName);
    }
}
