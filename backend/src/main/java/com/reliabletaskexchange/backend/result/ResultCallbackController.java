package com.reliabletaskexchange.backend.result;

import com.reliabletaskexchange.backend.result.ResultInboxRepository.RawReceipt;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Внутренний service-to-service callback результатов ({@code docs/result-api.md}). Пользовательская
 * аутентификация не требуется (внутренняя сеть Compose); остальные правила авторизации не меняются.
 *
 * <p>Тело читается сырыми байтами напрямую из потока запроса и не более {@code max-body-bytes + 1} байт, поэтому
 * Spring/Jackson не отвергают неразбираемый JSON до сохранения, а oversized-тело не читается целиком.
 */
@RestController
public class ResultCallbackController {

    public static final String PATH = "/api/external/results";

    private final ResultInboxService inbox;
    private final ResultProperties properties;

    public ResultCallbackController(ResultInboxService inbox, ResultProperties properties) {
        this.inbox = inbox;
        this.properties = properties;
    }

    @PostMapping(path = PATH, consumes = MediaType.ALL_VALUE)
    public ResponseEntity<?> receive(HttpServletRequest request) throws IOException {
        byte[] read = readBounded(request.getInputStream(), properties.maxBodyBytes());
        boolean truncated = read.length > properties.maxBodyBytes();
        byte[] stored = truncated ? Arrays.copyOf(read, properties.storedPrefixBytes()) : read;
        long declared = request.getContentLengthLong();
        String contentType = request.getContentType();
        RawReceipt raw = new RawReceipt(stored, read.length, truncated, declared < 0 ? null : declared,
                contentType == null ? null : contentType.substring(0, Math.min(100, contentType.length())),
                IncomingResult.sha256Hex(read));
        IncomingResult.Parsed parsed = truncated
                ? new IncomingResult.Parsed(null, ResultOutcome.PAYLOAD_TOO_LARGE, null)
                : IncomingResult.parse(read);

        ResultInboxService.Ingested result = inbox.ingest(raw, parsed);
        ResultOutcome outcome = result.outcome();
        if (outcome.success()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("outcome", outcome.name());
            body.put("duplicate", outcome == ResultOutcome.DUPLICATE);
            body.put("arrivalSeq", result.arrivalSeq());
            body.put("messageId", result.messageId().toString());
            return ResponseEntity.status(outcome.httpStatus()).contentType(MediaType.APPLICATION_JSON).body(body);
        }
        HttpStatus status = HttpStatus.valueOf(outcome.httpStatus());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail(outcome));
        problem.setProperty("code", outcome.name());
        problem.setProperty("arrivalSeq", result.arrivalSeq());
        if (result.errorField() != null) {
            problem.setProperty("field", result.errorField());
        }
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    /** Читает не более {@code limit + 1} байт: этого достаточно, чтобы понять, что тело слишком большое. */
    static byte[] readBounded(InputStream in, int limit) throws IOException {
        byte[] buffer = new byte[limit + 1];
        int size = 0;
        while (size < buffer.length) {
            int n = in.read(buffer, size, buffer.length - size);
            if (n < 0) {
                break;
            }
            size += n;
        }
        return Arrays.copyOf(buffer, size);
    }

    private static String detail(ResultOutcome outcome) {
        return switch (outcome) {
            case MESSAGE_ID_CONFLICT -> "messageId was already received with different content";
            case MALFORMED_JSON -> "Request body is not a valid JSON object";
            case PAYLOAD_TOO_LARGE -> "Request body exceeds the allowed size";
            case INVALID_FIELD -> "A field of the result message is missing, unknown or invalid";
            case SCHEMA_VERSION_UNSUPPORTED -> "Unsupported schemaVersion";
            case UNKNOWN_BUSINESS_KEY -> "businessKey does not belong to any task";
            default -> "Result rejected";
        };
    }
}
