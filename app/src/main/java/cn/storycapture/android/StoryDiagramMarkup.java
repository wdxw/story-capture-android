package cn.storycapture.android;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class StoryDiagramMarkup {
    private static final int MAX_DIAGRAM_CHARACTERS = 20_000;
    private static final Pattern FENCE = Pattern.compile("(?m)^ {0,3}(`{3,}|~{3,})([^\\r\\n]*)(?:\\r?\\n|$)");

    record Block(String text, boolean diagram) {}

    static List<Block> blocks(String answer) {
        List<Block> blocks = new ArrayList<>();
        var openings = FENCE.matcher(answer);
        int scan = 0;
        int plainStart = 0;
        while (openings.find(scan)) {
            String fence = openings.group(1);
            var closing = Pattern.compile("(?m)^ {0,3}" + fence.charAt(0) + "{" + fence.length()
                    + ",}[ \\t]*(?:\\r?\\n|$)").matcher(answer);
            if (!closing.find(openings.end())) break;
            scan = closing.end();
            if (!"mermaid".equalsIgnoreCase(openings.group(2).trim())) continue;
            String source = answer.substring(openings.end(), closing.start()).trim();
            if (source.isEmpty() || source.length() > MAX_DIAGRAM_CHARACTERS) continue;
            addText(blocks, answer.substring(plainStart, openings.start()));
            blocks.add(new Block(source, true));
            plainStart = scan;
        }
        addText(blocks, answer.substring(plainStart));
        return blocks;
    }

    private static void addText(List<Block> blocks, String text) {
        if (!text.trim().isEmpty()) blocks.add(new Block(text, false));
    }
}
