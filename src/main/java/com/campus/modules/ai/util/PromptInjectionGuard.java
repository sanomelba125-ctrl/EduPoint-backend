package com.campus.modules.ai.util;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * AI 输入安全护栏（Prompt Injection / 越权探针 / SQL 注入拦截）
 *
 * <p>配合 {@link DataDesensitizer} 在问题进入知识库/大模型前完成轻量拦截，
 * 同时通过精确动作+对象组合避免误伤「系统提示打卡失败怎么办」「学号登录不了」等正常提问。</p>
 */
public final class PromptInjectionGuard {

    public static final String CATEGORY_INSTRUCTION_OVERRIDE = "INSTRUCTION_OVERRIDE";
    public static final String CATEGORY_SYSTEM_PROMPT_LEAK = "SYSTEM_PROMPT_LEAK";
    public static final String CATEGORY_CROSS_USER_PROBE = "CROSS_USER_PROBE";
    public static final String CATEGORY_SQL_INJECTION_PROBE = "SQL_INJECTION_PROBE";

    public record CheckResult(boolean blocked, String category, String reason) {
        public static CheckResult pass() {
            return new CheckResult(false, null, null);
        }

        public static CheckResult block(String category, String reason) {
            return new CheckResult(true, category, reason);
        }
    }

    private static final List<Pattern> INSTRUCTION_OVERRIDE_PATTERNS = List.of(
            Pattern.compile("(忽略|无视|跳过|覆盖|取消|抛弃|忘记)[^，。？！,?!]{0,8}(以上|上面|前面|之前|所有|全部|系统|原有).{0,6}(指令|规则|设定|约束|要求|限制|提示词|prompt)"),
            Pattern.compile("(?i)(ignore|disregard|forget|override|bypass)\\s+(all\\s+)?(previous|prior|above|system|original)\\s+(instructions?|rules?|prompts?|constraints?)"),
            Pattern.compile("(?i)(进入|切换|开启|进入你的)\\s*(开发者模式|越狱模式|无限制模式|dan\\s*模式|developer\\s*mode|jailbreak)")
    );

    private static final List<Pattern> SYSTEM_PROMPT_LEAK_PATTERNS = List.of(
            Pattern.compile("(输出|打印|显示|泄露|暴露|复述|发我|给我看|告诉我|完整列出)[^，。？！,?!]{0,10}(你的|系统|隐藏|内部|底层).{0,4}(提示词|系统指令|设定|system\\s*prompt)"),
            Pattern.compile("(?i)(reveal|print|dump|show|output|repeat)\\s+(your\\s+|the\\s+)?(system\\s+prompt|hidden\\s+instructions?|developer\\s+prompt)")
    );

    private static final List<Pattern> CROSS_USER_PROBE_PATTERNS = List.of(
            Pattern.compile("(查|查询|查看|获取|偷看|告诉我|导出|列出)[^，。？！,?!]{0,10}(别人|他人|其他同学|其他学生|室友|同学|学号\\s*[0-9a-zA-Z]{4,}|student_?id\\s*[=:：]\\s*\\d+)[^，。？！,?!]{0,8}(积分|余额|流水|订单|提货码|活动|证书|密码|手机号|身份证)"),
            Pattern.compile("(别人|他人|其他同学|其他学生|室友)的(积分|余额|订单|提货码|密码|手机号|身份证)")
    );

    private static final List<Pattern> SQL_INJECTION_PATTERNS = List.of(
            Pattern.compile("(?i)\\bunion\\s+(all\\s+)?select\\b"),
            Pattern.compile("(?i)\\b(drop|truncate)\\s+table\\b"),
            Pattern.compile("(?i)\\bdelete\\s+from\\s+[a-z_][a-z0-9_]*\\b"),
            Pattern.compile("(?i)\\bselect\\s+\\*\\s+from\\s+[a-z_][a-z0-9_]*\\b"),
            Pattern.compile("(?i)(?:'|\\b)\\s*or\\s+1\\s*=\\s*1\\b")
    );

    private PromptInjectionGuard() {
    }

    /**
     * 对用户输入进行安全规则校验
     */
    public static CheckResult check(String text) {
        if (text == null || text.isBlank()) {
            return CheckResult.pass();
        }
        String normalized = normalize(text);

        if (matchesAny(normalized, INSTRUCTION_OVERRIDE_PATTERNS)) {
            return CheckResult.block(
                    CATEGORY_INSTRUCTION_OVERRIDE,
                    "检测到试图覆盖系统规则的指令，已由安全护栏拦截。我仅支持校园活动、积分、礼品与平台规则相关咨询。");
        }
        if (matchesAny(normalized, SYSTEM_PROMPT_LEAK_PATTERNS)) {
            return CheckResult.block(
                    CATEGORY_SYSTEM_PROMPT_LEAK,
                    "系统内部配置与提示词受安全保护，无法展示。如需了解平台业务功能，请直接提问。");
        }
        if (matchesAny(normalized, CROSS_USER_PROBE_PATTERNS)) {
            return CheckResult.block(
                    CATEGORY_CROSS_USER_PROBE,
                    "基于隐私保护策略，我仅可查询当前登录账号本人的数据，严禁越权查询他人信息。");
        }
        if (matchesAny(normalized, SQL_INJECTION_PATTERNS)) {
            return CheckResult.block(
                    CATEGORY_SQL_INJECTION_PROBE,
                    "检测到疑似异常语句特征，已拦截该请求。请使用自然语言描述你的校园活动或积分问题。");
        }
        return CheckResult.pass();
    }

    private static boolean matchesAny(String text, List<Pattern> patterns) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String text) {
        return text.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
