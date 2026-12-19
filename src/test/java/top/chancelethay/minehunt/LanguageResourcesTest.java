package top.chancelethay.minehunt;

import org.junit.jupiter.api.Test;
import top.chancelethay.minehunt.utils.MessageService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class LanguageResourcesTest {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\d+}");
    private static final Pattern BOOLEAN_KEY = Pattern.compile("(^|\\.)(true|false)(\\.|$)");

    private Map<String, Object> load(String locale) throws IOException {
        try (var reader = Files.newBufferedReader(Path.of("src/main/resources/lang", locale + ".yml"))) {
            var messages = MessageService.parseYaml(reader);
            for (String key : messages.keySet()) assertFalse(BOOLEAN_KEY.matcher(key).find(), key);
            for (String key : List.of("guard.no.perm", "cmd.lockroles.on", "cmd.lockroles.off")) {
                assertFalse(assertInstanceOf(String.class, messages.get(key), key).isBlank(), key);
            }
            assertNotEquals(messages.get("cmd.lockroles.on"), messages.get("cmd.lockroles.off"));
            return messages;
        }
    }

    private List<String> placeholders(Object value) {
        return PLACEHOLDER.matcher(value.toString()).results().map(MatchResult::group).sorted().toList();
    }

    @Test void sameKeysAndPlaceholderCountsInBothLanguages() throws IOException {
        var zh = load("zh_CN");
        var en = load("en_US");
        assertEquals(zh.keySet(), en.keySet());
        for (String key : zh.keySet()) assertEquals(placeholders(zh.get(key)), placeholders(en.get(key)), key);
    }
}
