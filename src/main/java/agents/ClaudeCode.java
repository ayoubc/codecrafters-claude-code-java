package agents;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.*;
import lsp.LanguageServerClient;
import skills.SkillLoader;
import skills.SkillMetaData;
import tools.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class ClaudeCode implements Agent {
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final String MODEL = "anthropic/claude-haiku-4.5";
    private static final SkillLoader skillLoader = SkillLoader.getInstance();

    private String apiKey;
    private String baseUrl;
    private OpenAIClient client;
    private LanguageServerClient lspClient;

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
        while (true) {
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
                for (ChatCompletionMessageToolCall toolCall : toolCalls) {
                    try {
                        ChatCompletionMessageFunctionToolCall fnToolCall = toolCall.function().get();
                        ChatCompletionMessageFunctionToolCall.Function fn = fnToolCall.function().get();
                        String toolCallId = fnToolCall.id().get();
                        paramsBuilder.addMessage(
                                ChatCompletionToolMessageParam.builder()
                                        .content(executeFunction(fn))
                                        .toolCallId(toolCallId)
                                        .build()
                        );
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                }
            } else if (ChatCompletion.Choice.FinishReason.STOP.equals(finishReason)) {
                return message.content().orElse("");
            }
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
