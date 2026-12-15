import SwiftUI
import UniformTypeIdentifiers
import AVFoundation

@main struct LocalASRApp: App { var body: some Scene { WindowGroup { ContentView() } } }
struct Segment: Codable { let start: Double; let end: Double; let primary: String; let secondary: String; var disputed: Bool { primary.filter{ !$0.isWhitespace && !$0.isPunctuation } != secondary.filter{ !$0.isWhitespace && !$0.isPunctuation } } }
func timestamp(_ t: Double) -> String { let n = Int(max(0,t)*1000); return String(format:"%02d:%02d:%02d,%03d",n/3600000,n/60000%60,n/1000%60,n%1000) }
func srt(_ segments: [Segment]) -> String { segments.enumerated().map { i,s in "\(i+1)\n\(timestamp(s.start)) --> \(timestamp(s.end))\n\(s.primary)\n" }.joined(separator:"\n") }
struct ContentView: View {
 @State private var audio: URL?
 @State private var importing = false
 @State private var status = "请选择录音"
 @State private var segments: [Segment] = []
 var body: some View { NavigationStack { List {
 Section("录音") { Button("导入音频") { importing = true }; Text(audio?.lastPathComponent ?? "未选择") }
 Section("模型") { Text("FunASR Paraformer / Whisper"); Text("当前原型尚未链接模型推理库").foregroundStyle(.secondary) }
 Section("状态") { Text(status); Button("检查录音") { guard let audio else { return }; do { let f = try AVAudioFile(forReading: audio); status = String(format:"音频时长 %.1f 秒；等待接入双模型", Double(f.length)/f.processingFormat.sampleRate) } catch { status = error.localizedDescription } }.disabled(audio == nil) }
 Section("转录结果") { ForEach(Array(segments.enumerated()),id: \.offset) { _,s in VStack(alignment:.leading) { Text(s.primary); if s.disputed { Text("核对："+s.secondary).foregroundStyle(.orange) } } }; if !segments.isEmpty { ShareLink(item:srt(segments)) { Text("分享 SRT 文本") } } }
 }.navigationTitle("本地转录") }.fileImporter(isPresented:$importing,allowedContentTypes:[.audio]) { result in do { let u = try result.get(); let access = u.startAccessingSecurityScopedResource(); defer { if access { u.stopAccessingSecurityScopedResource() } }; let target = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString+"-"+u.lastPathComponent); try FileManager.default.copyItem(at:u,to:target); audio = target; status = "已导入" } catch { status = error.localizedDescription } } }
}
