package com.opspilot.core.guardrail;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolRiskLevel;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Validates tool invocation arguments against declared ToolDescriptor parameter schemas
 * before executing write or diagnostic actions.
 */
@Component
public class ToolArgumentValidator {

    public ValidationResult validate(ToolDescriptor descriptor, Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;

        if (descriptor.riskLevel() == ToolRiskLevel.HIGH_RISK_WRITE) {
            for (Map.Entry<String, String> param : descriptor.parameters().entrySet()) {
                String name = param.getKey();
                Object val = args.get(name);
                if (val == null || String.valueOf(val).isBlank()) {
                    return ValidationResult.invalid("高危写操作工具 [" + descriptor.name() + "] 缺少必填参数: " + name);
                }
            }
        }

        for (Map.Entry<String, String> param : descriptor.parameters().entrySet()) {
            String name = param.getKey();
            String expectedType = param.getValue();
            if (!args.containsKey(name) || args.get(name) == null) {
                continue;
            }
            Object val = args.get(name);
            if ("integer".equalsIgnoreCase(expectedType)) {
                if (val instanceof Number) {
                    continue;
                }
                try {
                    Integer.parseInt(String.valueOf(val).trim());
                } catch (NumberFormatException ex) {
                    return ValidationResult.invalid("参数 [" + name + "] 必须为整数，实际值: " + val);
                }
            }
        }

        return ValidationResult.valid();
    }

    public record ValidationResult(boolean ok, String errorMessage) {
        public static ValidationResult valid() {
            return new ValidationResult(true, null);
        }

        public static ValidationResult invalid(String errorMessage) {
            return new ValidationResult(false, errorMessage);
        }
    }
}
