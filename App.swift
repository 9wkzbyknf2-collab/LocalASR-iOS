import SwiftUI
import UniformTypeIdentifiers
import AVFoundation
import SherpaOnnx

@main struct LocalASRApp: App { var body: some Scene { WindowGroup { ContentView() } } }
struct Segment: Identifiable, Codable {
 let id: UUID
 let start: Double
 let end: Double
 let primary: String
 let secondary: String
 var disputed: Bool { normalize(primary) != normalize(secondary) }
}
func normalize(_ s: String) -> String { s.lowercased().filter { !$0.isWhitespace && !$0.isPunctuation } }
func timestamp(_ t: Double) -> String {
 let n = Int(max(0,t)*1000)
 return String(format:"%02d:%02d:%02d,%03d",n/3600000,n/60000%60,n/1000%60,n%1000)
}
func conservative(_ s: String) -> String {
 // Only remove isolated filler clauses; preserve lexical hesitations and all disputed content.
 let pattern = #"(^|[，。！？；、\s])(?:嗯+|呃+|额+)(?=[，。！？；、\s]|$)"#
 return s.replacingOccurrences(of:pattern,with:"$1",options:.regularExpression)
}
func srt(_ rows: [Segment], clean: Bool) -> String {
 rows.enumerated().map { i,s in
 let content = clean && !s.disputed ? conservative(s.primary) : s.primary
 return "\(i+1)\n\(timestamp(s.start)) --> \(timestamp(s.end))\n\(content.isEmpty ? s.secondary : content)\n"
 }.joined(separator:"\n")
}
enum ASRError: LocalizedError {
 case missing(String), audio
 var errorDescription: String? { switch self { case .missing(let s): return "模型文件缺失："+s; case .audio: return "无法读取音频" } }
}
struct Engine {
 static func file(_ name: String, _ ext: String) throws -> String {
 guard let url = Bundle.main.url(forResource:name,withExtension:ext) else { throw ASRError.missing(name+"."+ext) }
 return url.path
 }
 static func run(_ url: URL, progress: @escaping (Double)->Void) throws -> [Segment] {
 let p = sherpaOnnxOfflineParaformerModelConfig(model:try file("paraformer","onnx"))
 var pc = sherpaOnnxOfflineRecognizerConfig(featConfig:sherpaOnnxFeatureConfig(sampleRate:16000,featureDim:80),modelConfig:sherpaOnnxOfflineModelConfig(tokens:try file("paraformer-tokens","txt"),paraformer:p,debug:0,modelType:"paraformer"))
 let primary = SherpaOnnxOfflineRecognizer(config:&pc)
 let w = sherpaOnnxOfflineWhisperModelConfig(encoder:try file("whisper-encoder","onnx"),decoder:try file("whisper-decoder","onnx"))
 var wc = sherpaOnnxOfflineRecognizerConfig(featConfig:sherpaOnnxFeatureConfig(sampleRate:16000,featureDim:80),modelConfig:sherpaOnnxOfflineModelConfig(tokens:try file("whisper-tokens","txt"),whisper:w,debug:0,modelType:"whisper"))
 let secondary = SherpaOnnxOfflineRecognizer(config:&wc)
 let input = try AVAudioFile(forReading:url,commonFormat:.pcmFormatFloat32,interleaved:false)
 let format = input.processingFormat
 let rate = Int(format.sampleRate.rounded())
 guard rate > 0, format.channelCount > 0 else { throw ASRError.audio }
 let capacity = AVAudioFrameCount(rate*12)
 guard let buffer = AVAudioPCMBuffer(pcmFormat:format,frameCapacity:capacity) else { throw ASRError.audio }
 var rows:[Segment] = []
 while input.framePosition < input.length {
 let start = Double(input.framePosition)/format.sampleRate
 try input.read(into:buffer,frameCount:capacity)
 let n = Int(buffer.frameLength)
 guard n > 0, let channels = buffer.floatChannelData else { break }
 var samples = [Float](repeating:0,count:n)
 for channel in 0..<Int(format.channelCount) {
 for i in 0..<n { samples[i] += channels[channel][i]/Float(format.channelCount) }
 }
 let a = primary.decode(samples:samples,sampleRate:rate).text
 let b = secondary.decode(samples:samples,sampleRate:rate).text
 let end = Double(input.framePosition)/format.sampleRate
 if !a.isEmpty || !b.isEmpty { rows.append(Segment(id:UUID(),start:start,end:end,primary:a,secondary:b)) }
 progress(Double(input.framePosition)/Double(max(1,input.length)))
 }
 return rows
 }
}
struct ContentView: View {
 @State private var audio:URL?
 @State private var importing = false
 @State private var status = "请选择录音"
 @State private var busy = false
 @State private var progress = 0.0
 @State private var rows:[Segment] = []
 @State private var clean = true
 @State private var exports:[URL] = []
 var body: some View {
 NavigationStack {
 List {
 Section("录音") {
 Button("导入音频") { importing = true }.disabled(busy)
 Text(audio?.lastPathComponent ?? "未选择")
 Button("开始双模型转录") { start() }.disabled(audio == nil || busy)
 if busy { ProgressView(value:progress) }
 Text(status)
 }
 Section("识别设置") {
 Text("Paraformer INT8 主识别 / Whisper Small INT8 核对")
 Toggle("保守精简孤立语气词",isOn:$clean)
 Text("时间戳为12秒切片范围；分歧保留原文，不自动猜测。").font(.caption)
 }
 if !rows.isEmpty {
 Section("导出") {
 Button("生成 TXT / SRT / 核对报告") { export() }
 ForEach(exports,id:\.self) { u in ShareLink(item:u) { Text(u.lastPathComponent) } }
 }
 Section("逐段核对") {
 ForEach(rows) { s in VStack(alignment:.leading,spacing:6) {
 Text(timestamp(s.start)+" – "+timestamp(s.end)).font(.caption)
 Text(s.primary.isEmpty ? "主模型无结果" : (clean && !s.disputed ? conservative(s.primary) : s.primary))
 if s.disputed { Text("核对："+s.secondary).foregroundStyle(.orange) }
 } }
 }
 }
 }.navigationTitle("本地转录")
 }.fileImporter(isPresented:$importing,allowedContentTypes:[.audio]) { result in
 do {
 let u = try result.get()
 let access = u.startAccessingSecurityScopedResource()
 defer { if access { u.stopAccessingSecurityScopedResource() } }
 let target = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString+"-"+u.lastPathComponent)
 try FileManager.default.copyItem(at:u,to:target)
 audio = target; rows=[]; exports=[]; status="已导入"
 } catch { status=error.localizedDescription }
 }
 }
 func start() {
 guard let audio else { return }
 busy=true; progress=0; rows=[]; exports=[]; status="正在本地识别，请保持应用在前台"
 DispatchQueue.global(qos:.userInitiated).async {
 do {
 let result = try Engine.run(audio) { p in DispatchQueue.main.async { progress=p } }
 DispatchQueue.main.async { rows=result; busy=false; status="完成，共\(result.count)段，\(result.filter{$0.disputed}.count)段待核对" }
 } catch { DispatchQueue.main.async { busy=false; status=error.localizedDescription } }
 }
 }
 func export() {
 do {
 let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString,isDirectory:true)
 try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:true)
 let raw = rows.map{$0.primary}.joined(separator:"\n")
 let edited = rows.map{ $0.disputed ? ($0.primary.isEmpty ? $0.secondary : $0.primary) : conservative($0.primary) }.joined(separator:"\n")
 let report = rows.filter{$0.disputed}.map{ "\(timestamp($0.start))\n主：\($0.primary)\n核：\($0.secondary)" }.joined(separator:"\n\n")
 let files = [("原始逐字稿.txt",raw),("精简逐字稿.txt",edited),("字幕.srt",srt(rows,clean:clean)),("待核对.txt",report)]
 exports = try files.map{ name,contents in let u=dir.appendingPathComponent(name); try contents.write(to:u,atomically:true,encoding:.utf8); return u }
 } catch { status=error.localizedDescription }
 }
}
