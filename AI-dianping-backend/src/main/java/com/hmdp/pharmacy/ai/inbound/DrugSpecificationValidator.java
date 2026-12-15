package com.hmdp.pharmacy.ai.inbound;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic drug specification validator that normalizes mass/volume dosage units
 * (e.g., 0.25g == 250mg, 0.5L == 500ml) while rejecting mismatched strengths or pack sizes.
 */
public final class DrugSpecificationValidator {
    private static final Pattern DOSAGE_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(kg|mg|ug|mcg|g|ml|l)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MULTIPLIER_PATTERN = Pattern.compile(
            "(?<=\\d|mg|ml)\\s*[xX×*＊]\\s*(?=\\d)");

    private DrugSpecificationValidator() { }

    public static boolean matches(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        String normLeft = canonicalize(left);
        String normRight = canonicalize(right);
        return !normLeft.isBlank() && normLeft.equals(normRight);
    }

    public static String canonicalize(String specification) {
        if (specification == null) {
            return "";
        }
        String lowered = specification.toLowerCase(Locale.ROOT).strip();
        Matcher matcher = DOSAGE_PATTERN.matcher(lowered);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            BigDecimal amount = new BigDecimal(matcher.group(1));
            String unit = matcher.group(2).toLowerCase(Locale.ROOT);
            String replacement = switch (unit) {
                case "kg" -> formatDecimal(amount.multiply(new BigDecimal("1000000"))) + "mg";
                case "g" -> formatDecimal(amount.multiply(new BigDecimal("1000"))) + "mg";
                case "mg" -> formatDecimal(amount) + "mg";
                case "ug", "mcg" -> formatDecimal(amount.divide(new BigDecimal("1000"))) + "mg";
                case "l" -> formatDecimal(amount.multiply(new BigDecimal("1000"))) + "ml";
                case "ml" -> formatDecimal(amount) + "ml";
                default -> formatDecimal(amount) + unit;
            };
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        String unifiedMultiplier = MULTIPLIER_PATTERN.matcher(sb.toString()).replaceAll("");
        return unifiedMultiplier.replaceAll("[^\\p{IsAlphabetic}\\p{IsDigit}]", "");
    }

    private static String formatDecimal(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0).toPlainString() : stripped.toPlainString();
    }
}
