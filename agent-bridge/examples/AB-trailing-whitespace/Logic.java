package bridge.dynamic.checks;

import com.codepilot1c.core.edt.development.dynamic.spi.*;

public final class Logic implements CheckLogic {
    public void evaluate(CheckContext context, ResultSink sink) {
        String text = context.sourceText();
        boolean literal = false;
        for (int start = 0; start < text.length();) {
            if (context.isCancelled()) return;
            int end = start;
            while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') end++;
            int last = end;
            while (last > start && (text.charAt(last-1) == ' ' || text.charAt(last-1) == '\t')) last--;
            for (int i = start; i < last; i++) {
                char ch = text.charAt(i);
                if (!literal && ch == '/' && i+1 < last && text.charAt(i+1) == '/') break;
                if (ch != '"') continue;
                if (literal && i+1 < last && text.charAt(i+1) == '"') i++;
                else literal = !literal;
            }
            if (!literal && last > start && last < end)
                sink.addIssue("Лишние пробельные символы", last, end-last);
            start = end + 1;
            if (start < text.length() && text.charAt(end) == '\r' && text.charAt(start) == '\n') start++;
        }
    }
}
