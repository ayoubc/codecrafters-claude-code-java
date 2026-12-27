package lsp.payloads.notifications;

import java.util.List;

public record DidChange(String method, Params params) {
    public static DidChange of(String uri, int version, String text) {
        return new DidChange(
                "textDocument/didChange",
                new Params(
                        new VersionedTextDocumentIdentifier(uri, version),
                        List.of(new TextDocumentContentChangeEvent(text))
                )
        );
    }

    public record Params(
            VersionedTextDocumentIdentifier textDocument,
            List<TextDocumentContentChangeEvent> contentChanges
    ) {}

    public record VersionedTextDocumentIdentifier(String uri, int version) {}

    public record TextDocumentContentChangeEvent(String text) {}
}
