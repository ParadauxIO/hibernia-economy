package io.paradaux.hibernia.testsupport;

import java.util.Locale;
import java.util.ResourceBundle;
import net.kyori.adventure.text.minimessage.MiniMessage;

/** Read the bundled wording for a captured message call with simple text placeholders. */
public final class MessageText {
    private MessageText() {}

    public static String plain(String key, Object... placeholders) {
        String template = ResourceBundle.getBundle("messages", Locale.ROOT).getString(key);
        String text = MiniMessage.miniMessage().stripTags(template);
        for (int i = 0; i < placeholders.length; i += 2) {
            text = text.replace("{" + placeholders[i] + "}", String.valueOf(placeholders[i + 1]));
        }
        return text;
    }
}
