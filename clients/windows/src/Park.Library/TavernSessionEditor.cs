using System.Text.Json;
using System.Text.Json.Nodes;
using Park.Core.Configuration;
using Park.Native;
using Park.Native.Bindings;

namespace Park.Library;

/// <summary>浏览已存会话总走临时快照；只有用户明确确认的改动才允许打开持久写句柄。</summary>
public sealed class TavernSessionEditor:IDisposable
{
    readonly string id;readonly AppSettings.PlaybackHistoryScope privacy;
    TavernChat? saved;
    readonly TavernChat temporary;readonly WindowProgress store;
    public string Document{get;private set;}
    public string Id => id;
    internal TavernSessionEditor(string id,AppSettings.PlaybackHistoryScope privacy,TavernChat temporary,WindowProgress store){
        this.id=id;this.privacy=privacy;this.temporary=temporary;this.store=store;Document=temporary.Document();
    }
    static JsonObject Doc(string text)=>JsonNode.Parse(text)!.AsObject();
    public (string Name,string Description) Persona(){
        var d=Doc(Document);return(d["userName"]?.ToString()??"",d["persona"]?.ToString()??"");
    }
    public string[] Books()=>Doc(Document)["books"]?.Deserialize<string[]>()??[];
    public Task SetBooksAsync(IReadOnlyList<string> expected,IReadOnlyList<string> chosen,CancellationToken ct=default){
        var op=new JsonObject{["action"]="books",["expected"]=JsonSerializer.SerializeToNode(expected),["uids"]=JsonSerializer.SerializeToNode(chosen)};
        return ApplyAsync(chat=>chat.Change(op.ToJsonString()),ct);
    }
    public Task SetPersonaAsync(string expectedName,string expectedDescription,string name,string description,CancellationToken ct=default){
        var op=new JsonObject{["action"]="details",["userName"]=string.IsNullOrWhiteSpace(name)?"User":name.Trim(),["persona"]=description};
        return ApplyAsync(chat=>{var current=Doc(chat.Document());
            if((current["userName"]?.ToString()??"")!=expectedName||(current["persona"]?.ToString()??"")!=expectedDescription)throw new InvalidOperationException("session_changed");
            return chat.Change(op.ToJsonString());},ct);
    }
    public Task ChangeMessageAsync(string expected, int index, string action, string text = "", CancellationToken ct = default) =>
        ApplyAsync(chat => {
            if (chat.Document() != expected) throw new InvalidOperationException("session_changed");
            var messages = Doc(expected)["messages"]!.AsArray();
            if (index < 0 || index >= messages.Count) throw new ArgumentOutOfRangeException(nameof(index));
            var op = new JsonObject { ["index"] = index, ["expected"] = messages[index]!.DeepClone() };
            switch (action)
            {
                case "editMessage" when !string.IsNullOrWhiteSpace(text):
                    op["action"] = action;
                    op["text"] = text;
                    break;
                case "alternative":
                    op["action"] = action;
                    break;
                case "rollback" when index + 1 < messages.Count:
                case "delete":
                    op["action"] = "truncate";
                    op["keep"] = action == "rollback";
                    break;
                default: throw new ArgumentException(nameof(action));
            }
            return chat.Change(op.ToJsonString());
        }, ct);
    public Task SaveDraftAsync(string text, CancellationToken ct = default)
    {
        var expected = Doc(Document)["inputDraft"]?.ToString() ?? "";
        if (expected == text) return Task.CompletedTask;
        return ApplyAsync(chat => chat.Change(JsonSerializer.Serialize(new { action = "input", expected, text })), ct);
    }

    public Task BeginReplyAsync(string mode, string text, CancellationToken ct = default) =>
        ApplyAsync(chat => chat.Change(JsonSerializer.Serialize(new { action = "begin", mode, text })), ct);
    public Task<string> PromptAsync(string config, string terms, string mode, CancellationToken ct = default) =>
        Task.Run(() => Doc((saved ?? temporary).Prompt(config, terms, mode))["messages"]!.ToJsonString(), ct);
    public Task SetSummaryAsync(string expected,string memory,CancellationToken ct) =>
        ApplyAsync(chat=>{
            if(chat.Document()!=expected) throw new InvalidOperationException("session_changed");
            return chat.Change(JsonSerializer.Serialize(new {action="details",memory}));
        },ct);
    public Task CheckpointAsync(string text, CancellationToken ct = default) =>
        ApplyAsync(chat => chat.Change(JsonSerializer.Serialize(new { action = "checkpoint", text })), ct);
    public Task FinishAsync(string status, string text, CancellationToken ct = default) =>
        ApplyAsync(chat => chat.Change(JsonSerializer.Serialize(new { action = "finish", status, text })), ct);
    public Task RecoverAsync(CancellationToken ct = default) =>
        ApplyAsync(chat => chat.Change(JsonSerializer.Serialize(new { action = "recover" })), ct);
    /// <summary>Create a persistent branch from a selected message without replacing the source session.</summary>
    public Task<string> BranchAsync(int messageIndex, CancellationToken ct = default) {
        if (messageIndex < 0) throw new ArgumentOutOfRangeException(nameof(messageIndex));
        if (privacy.Enabled)
            return store.ApplySavedTavernChangeAsync(id,
                act => AppSettings.Instance.CommitPlaybackIfAllowed(privacy, act),
                chat => { using var branch = chat.Branch((uint)messageIndex); return branch.Document(); }, ct);
        return Task.Run(() => {
            ct.ThrowIfCancellationRequested();
            using var branch = temporary.Branch((uint)messageIndex);
            return branch.Document();
        }, ct);
    }
    async Task ApplyAsync(Func<TavernChat,string> change,CancellationToken ct){
        ct.ThrowIfCancellationRequested();
        // Keep the chat alive from begin through finish. Reopening a pending reply recovers it.
        if (privacy.Enabled)
            saved ??= await store.OpenSavedChatAsync(id, act=>AppSettings.Instance.CommitPlaybackIfAllowed(privacy,act),ct).ConfigureAwait(false);
        Document=await Task.Run(()=>{
            ct.ThrowIfCancellationRequested();
            if (!privacy.Enabled) return change(temporary);
            string? next=null;
            AppSettings.Instance.CommitPlaybackIfAllowed(privacy,()=>next=change(saved!));
            return next??throw new InvalidOperationException("session_privacy_changed");
        },ct).ConfigureAwait(false);
    }
    public Task<byte[]> ExportAsync(CancellationToken ct)=>privacy.Enabled?store.ExportTavernSessionAsync(id,ct):Task.Run(temporary.ExportSession,ct);
    public void Dispose(){saved?.Dispose();temporary.Dispose();}
}
