package com.sidis.airportservice.Airport.infrastructure.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.AttributeType;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;

import java.util.List;
import java.util.regex.Pattern;

/**
 * RGPD (ticket #60): apaga credenciais de qualquer texto antes de sair do serviço para o Loki ou o Jaeger.
 * Cobre JWTs em claro, headers {@code Authorization: Bearer/Basic ...}, pares {@code password=...},
 * {@code client_secret=...}, {@code token=...} (query strings, corpos form) e os mesmos campos em JSON.
 *
 * <p>É uma segunda linha de defesa: o código não regista tokens nem passwords (o access log só tem
 * método, caminho, status e duração), mas uma mensagem de exceção ou uma query string podem trazê-los.</p>
 */
public final class SensitiveDataMasker {

    public static final String REDACTED = "[REDACTED]";

    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*");
    private static final Pattern AUTH_SCHEME = Pattern.compile("(?i)\\b(Bearer|Basic)\\s+[^\\s,;\"']+");
    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|client_secret|access_token|refresh_token|id_token|token|api[_-]?key)"
                    + "=[^&\\s,;\"']+");
    private static final Pattern JSON_FIELD = Pattern.compile(
            "(?i)\"(password|passwd|pwd|secret|client_secret|access_token|refresh_token|id_token|token|api[_-]?key)\"\\s*:\\s*\"[^\"]*\"");

    private SensitiveDataMasker() {
    }

    public static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String masked = JWT.matcher(value).replaceAll(REDACTED);
        masked = AUTH_SCHEME.matcher(masked).replaceAll("$1 " + REDACTED);
        masked = KEY_VALUE.matcher(masked).replaceAll("$1=" + REDACTED);
        return JSON_FIELD.matcher(masked).replaceAll("\"$1\":\"" + REDACTED + "\"");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Attributes mask(Attributes attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return attributes;
        }
        AttributesBuilder builder = Attributes.builder();
        attributes.forEach((key, value) -> {
            if (key.getType() == AttributeType.STRING) {
                builder.put((AttributeKey<String>) key, mask((String) value));
            } else if (key.getType() == AttributeType.STRING_ARRAY) {
                builder.put((AttributeKey<List<String>>) key,
                        ((List<String>) value).stream().map(SensitiveDataMasker::mask).toList());
            } else {
                builder.put((AttributeKey) key, value);
            }
        });
        return builder.build();
    }
}
