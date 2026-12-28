package agents;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.*;
import lsp.LanguageServerClient;
import skills.SkillLoader;
import skills.SkillMetaData;
import tools.*;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

public class ClaudeCode implements Agent {
    private static final ObjectMapper mapper = createMapper();
    private static final String MODEL = "anthropic/claude-haiku-4.5";
    private static final SkillLoader skillLoader = SkillLoader.getInstance();

    private String apiKey;
    private String baseUrl;
    private OpenAIClient client;
    private LanguageServerClient lspClient;

    private int notificationCursor = 0;
    private final Map<String, Integer> lastAcceptedVersionByUri = new HashMap<>();
    private final Map<String, Set<DiagnosticEntry>> lastShownDiagnosticsByUri = new HashMap<>();

    private record PendingToolMessage(String toolCallId, String output) {}

    private record DiagnosticEntry(int line, int character, String message) {
        static DiagnosticEntry fromLsp(LspDiagnostic diag) {
            int line = 1;
            int character = 1;
            if (diag.range() != null && diag.range().start() != null) {
                line = diag.range().start().line() + 1;
                character = diag.range().start().character() + 1;
            }
            String message = diag.message() != null ? diag.message() : "";
            return new DiagnosticEntry(line, character, message);
        }

        String formatLine() {
            return "  [Line " + line + ":" + character + "] " + message;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record NotificationsResponse(Integer cursor, List<LspNotification> notifications) {}

    private record LspNotification(String method, PublishDiagnosticsParams params) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PublishDiagnosticsParams(
            String uri,
            Integer version,
            List<LspDiagnostic> diagnostics
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record LspDiagnostic(LspRange range, String message) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record LspRange(LspPosition start) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record LspPosition(int line, int character) {}

    private static final class LspNotificationDeserializer extends StdDeserializer<LspNotification> {
        LspNotificationDeserializer() {
            super(LspNotification.class);
        }

        @Override
        public LspNotification deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String method = null;
            PublishDiagnosticsParams params = null;

            if (!p.isExpectedStartObjectToken()) {
                p.skipChildren();
                return new LspNotification(null, null);
            }

            while (p.nextToken() != JsonToken.END_OBJECT) {
                String field = p.currentName();
                p.nextToken();
                if ("method".equals(field)) {
                    method = p.getValueAsString(null);
                } else if ("params".equals(field)) {
                    if ("textDocument/publishDiagnostics".equals(method) && p.currentToken().isStructStart()) {
                        params = ctxt.readValue(p, PublishDiagnosticsParams.class);
                    } else {
                        p.skipChildren();
                    }
                } else {
                    p.skipChildren();
                }
            }
            return new LspNotification(method, params);
        }
    }

    private static ObjectMapper createMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        SimpleModule module = new SimpleModule();
        module.addDeserializer(LspNotification.class, new LspNotificationDeserializer());
        objectMapper.registerModule(module);
        return objectMapper;
    }

    public ClaudeCode() {
        this(null);
    }

    public ClaudeCode(LanguageServerClient lspClient) {
        apiKey = System.getenv("OPENROUTER_API_KEY");
        baseUrl = System.getenv("OPENROUTER_BASE_URL");

        if (baseUrl == null || baseUrl.isEmpty()) {
            baseUrl = "https://openrouter.ai/api/v1";
        }
        if (apiKey == null || apiKey.isEmpty()) {
            throw new RuntimeException("OPENROUTER_API_KEY is not set");
        }

        this.lspClient = lspClient;

        client = OpenAIOkHttpClient.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .build();
    }

    private ChatCompletionCreateParams.Builder createParamBuilder(String prompt) {
        return ChatCompletionCreateParams.builder()
                .model(MODEL)
                .addTool(new Read().toChatCompletionTool())
                .addTool(new Write().toChatCompletionTool())
                .addTool(new Bash().toChatCompletionTool())
                .addTool(new Skill().toChatCompletionTool())
                .addTool(new LSP().toChatCompletionTool())
                .addSystemMessage(prompt);
    }

    public void run(String prompt) {
        prompt = prompt.trim();

        ChatCompletionCreateParams.Builder createParamsBuilder = createParamBuilder(buildSystemPrompt());

        addSkillMessages(prompt, createParamsBuilder);

        String result = runAgentLoop(createParamsBuilder);
        if (result != null && !result.isEmpty()) {
            System.out.println(result);
        }
    }

    private String runAgentLoop(ChatCompletionCreateParams.Builder paramsBuilder) {
        boolean firstRequest = true;
        while (true) {
            if (!firstRequest) {
                String diagnosticsFeedback = pollNewDiagnosticsFeedback();
                if (diagnosticsFeedback != null && !diagnosticsFeedback.isEmpty()) {
                    paramsBuilder.addUserMessage(diagnosticsFeedback);
                }
            }
            firstRequest = false;

            ChatCompletion response = client.chat().completions().create(paramsBuilder.build());
            List<ChatCompletion.Choice> choices = response.choices().get();
            if (choices.isEmpty()) {
                throw new RuntimeException("no choices in response");
            }

            ChatCompletion.Choice choice = choices.getFirst();
            ChatCompletionMessage message = choice.message().get();
            paramsBuilder.addMessage(message);

            ChatCompletion.Choice.FinishReason finishReason = choice.finishReason().orElse(null);
            if (ChatCompletion.Choice.FinishReason.TOOL_CALLS.equals(finishReason)) {
                List<ChatCompletionMessageToolCall> toolCalls = message.toolCalls().orElse(null);
                if (toolCalls == null || toolCalls.isEmpty()) {
                    throw new IllegalStateException("no tool calls found in the message");
                }
                List<PendingToolMessage> pending = new ArrayList<>();
                for (ChatCompletionMessageToolCall toolCall : toolCalls) {
                    try {
                        ChatCompletionMessageFunctionToolCall fnToolCall = toolCall.function().get();
                        ChatCompletionMessageFunctionToolCall.Function fn = fnToolCall.function().get();
                        String toolCallId = fnToolCall.id().get();
                        pending.add(new PendingToolMessage(toolCallId, executeFunction(fn)));
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                }

                String diagBlock = pollNewDiagnosticsFeedback();
                for (int i = 0; i < pending.size(); i++) {
                    PendingToolMessage item = pending.get(i);
                    String content = (i == pending.size() - 1 && diagBlock != null && !diagBlock.isEmpty())
                            ? item.output() + "\n\n" + diagBlock
                            : item.output();
                    paramsBuilder.addMessage(
                            ChatCompletionToolMessageParam.builder()
                                    .toolCallId(item.toolCallId())
                                    .content(content)
                                    .build()
                    );
                }
            } else if (ChatCompletion.Choice.FinishReason.STOP.equals(finishReason)) {
                return message.content().orElse("");
            }
        }
    }

    private String pollNewDiagnosticsFeedback() {
        if (lspClient == null) {
            return null;
        }
        try {
            String rawJson = lspClient.notifications(notificationCursor, 0);
            if (rawJson == null || rawJson.isBlank()) {
                return null;
            }

            NotificationsResponse response = mapper.readValue(rawJson, NotificationsResponse.class);
            if (response == null) {
                return null;
            }
            if (response.cursor() != null) {
                notificationCursor = response.cursor();
            }
            if (response.notifications() == null || response.notifications().isEmpty()) {
                return null;
            }

            Map<String, List<String>> newlyAddedByFile = new LinkedHashMap<>();

            for (LspNotification notif : response.notifications()) {
                if (notif == null || !"textDocument/publishDiagnostics".equals(notif.method())) {
                    continue;
                }
                PublishDiagnosticsParams params = notif.params();
                if (params == null || params.uri() == null || params.uri().isBlank()) {
                    continue;
                }

                String uri = params.uri();
                Integer version = params.version();
                Integer clientVersion = lookupClientDocumentVersion(uri);
                Integer lastAcceptedVersion = lastAcceptedVersionByUri.get(uri);

                if (version != null) {
                    if (clientVersion != null && !version.equals(clientVersion)) {
                        continue;
                    }
                    if (clientVersion == null && lastAcceptedVersion != null && !version.equals(lastAcceptedVersion)) {
                        continue;
                    }
                    lastAcceptedVersionByUri.put(uri, version);
                }

                List<DiagnosticEntry> current = new ArrayList<>();
                if (params.diagnostics() != null) {
                    for (LspDiagnostic diag : params.diagnostics()) {
                        if (diag != null) {
                            current.add(DiagnosticEntry.fromLsp(diag));
                        }
                    }
                }

                Set<DiagnosticEntry> previousShown = lastShownDiagnosticsByUri.getOrDefault(uri, Set.of());
                Set<DiagnosticEntry> currentSet = new LinkedHashSet<>(current);

                List<String> addedForFile = newlyAddedByFile.computeIfAbsent(toRelativePath(uri), k -> new ArrayList<>());
                for (DiagnosticEntry entry : current) {
                    if (!previousShown.contains(entry)) {
                        addedForFile.add(entry.formatLine());
                    }
                }

                lastShownDiagnosticsByUri.put(uri, currentSet);
            }

            newlyAddedByFile.values().removeIf(List::isEmpty);
            if (newlyAddedByFile.isEmpty()) {
                return null;
            }

            StringBuilder sb = new StringBuilder("<new-diagnostics>The following new diagnostic issues were detected:\n");
            for (var entry : newlyAddedByFile.entrySet()) {
                sb.append("\n").append(entry.getKey()).append(":\n");
                for (String lineEntry : entry.getValue()) {
                    sb.append(lineEntry).append("\n");
                }
            }
            sb.append("</new-diagnostics>");
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private Integer lookupClientDocumentVersion(String uri) {
        if (lspClient == null) {
            return null;
        }
        for (String methodName : List.of("documentVersion", "getDocumentVersion", "lastSentVersion")) {
            try {
                Method m = lspClient.getClass().getMethod(methodName, String.class);
                Object val = m.invoke(lspClient, uri);
                if (val instanceof Integer i) {
                    return i;
                }
                if (val instanceof Number n) {
                    return n.intValue();
                }
            } catch (ReflectiveOperationException ignored) {
                // Fall back to next candidate or version-tracking map.
            }
        }
        return null;
    }

    private String toRelativePath(String uri) {
        try {
            Path p = Path.of(URI.create(uri));
            Path cwd = Path.of("").toAbsolutePath().normalize();
            if (p.isAbsolute() && p.normalize().startsWith(cwd)) {
                return cwd.relativize(p.normalize()).toString().replace('\\', '/');
            }
            return p.getFileName() != null ? p.getFileName().toString() : uri;
        } catch (Exception ignored) {
            return uri;
        }
    }

    private String runSubagent(String skillPrompt) {
        ChatCompletionCreateParams.Builder subagentBuilder = createParamBuilder(skillPrompt);
        return runAgentLoop(subagentBuilder);
    }

    private void addSkillMessages(String prompt, ChatCompletionCreateParams.Builder builder) {
        List<String> content = loadSkills(prompt);
        content.forEach(builder::addUserMessage);
    }

    private List<String> loadSkills(String prompt) {
        String[] parts = prompt.split("\\s+");

        List<String> skills = new ArrayList<>();
        StringBuilder arguments = new StringBuilder();
        boolean expanding = true;
        for (String str : parts) {
            var skill = str.startsWith("/") ? str.substring(1) : str;
            if (skillLoader.isSkill(skill) && expanding) {
                skills.add(skill);
            } else {
                expanding = false;
                arguments.append(str).append(" ");
            }
        }

        List<String> content = new ArrayList<>();
        String remainingArgs = arguments.toString();

        skills.forEach(skill -> {
            String skillBody = loadSkillBody(skill, remainingArgs);
            if (skillBody != null && !skillBody.isEmpty()) content.add(skillBody);
        });

        if (content.isEmpty()) {
            return List.of(prompt);
        }
        return content;
    }

    private String buildSystemPrompt() {
        StringBuilder sb = new StringBuilder("You have access to the following skills:\n\n");
        List<SkillMetaData> skills = skillLoader.loadSkillsMetaData();

        for (SkillMetaData skill : skills) {
            sb.append("- ")
                    .append(skill.name())
                    .append(": ")
                    .append(skill.description())
                    .append("\n");
        }
        return sb.toString();
    }

    private String loadSkillBody(String skillName, String args) {
        try {
            return skillLoader.loadSkillBody(skillName, args);
        } catch (IOException e) {
            System.err.println("Could not load body of the skill: " + skillName);
            e.printStackTrace();
        }
        return null;
    }

    private String executeFunction(ChatCompletionMessageFunctionToolCall.Function fun) throws JsonProcessingException {
        String name = fun.name().get();
        String arguments = fun.arguments().get();
        Tool tool = switch (name) {
            case "Read" -> mapper.readValue(arguments, Read.class);
            case "Write" -> {
                Write write = mapper.readValue(arguments, Write.class);
                write.setLspClient(this.lspClient);
                yield write;
            }
            case "Bash" -> mapper.readValue(arguments, Bash.class);
            case "Skill" -> {
                Skill skill = mapper.readValue(arguments, Skill.class);
                skill.setSubAgentRunner(this::runSubagent);
                yield skill;
            }
            case "LSP" -> {
                LSP lsp = mapper.readValue(arguments, LSP.class);
                lsp.setLspClient(this.lspClient);
                yield lsp;
            }
            default -> throw new IllegalArgumentException("Unsupported function " + name);
        };
        return tool.execute().toString();
    }
}
