// SPDX-License-Identifier: GPL-3.0-or-later
package com.emanuelef.remote_capture;

import android.content.Context;
import android.util.Base64;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import com.emanuelef.remote_capture.model.AppDescriptor;
import com.emanuelef.remote_capture.model.ConnectionDescriptor;
import com.emanuelef.remote_capture.model.PayloadChunk;
import org.json.JSONObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class PacketLabExport {
    private PacketLabExport() {}
    public interface Ready { void accept(Options options); }

    public static final class Options {
        final List<ConnectionDescriptor> connections;
        final ConnectionsRegister register;
        final boolean[] fields;
        final int format, encoding;
        final boolean zip;
        final long limit;
        Options(List<ConnectionDescriptor> connections, ConnectionsRegister register,
                boolean[] fields, int format, int encoding, boolean zip, long limit) {
            this.connections = new ArrayList<>(connections);
            this.register = register;
            this.fields = fields.clone();
            this.format = format;
            this.encoding = encoding;
            this.zip = zip;
            this.limit = limit;
        }
        public String extension() {
            return zip ? "zip" : innerExtension();
        }
        String innerExtension() { return new String[]{"csv","json","jsonl"}[format]; }
    }

    private static final String HELP =
            "HTTP・平文WebSocket：記録済み本文を読み取れます。\n"
            + "HTTPS / TLS / WSS：復号済みのデータのみ平文です。Packet Labのライブ記録ではTLS復号は無効です。\n"
            + "QUIC / HTTP/3：暗号化されたデータはそのままです。DNS・その他TCP/UDPは形式や暗号化によります。\n"
            + "詳細モードで記録したペイロードのみ保存できます。未取得・途中で切れたデータは復元できません。\n"
            + "HTTPヘッダーはHTTPチャンク先頭に完全なヘッダーがある場合のみ抽出します。本文選択時は生チャンク全体（ヘッダーを含む場合あり）です。\n"
            + "本文・URL・ヘッダーには認証情報や個人情報が含まれることがあります。共有前に確認してください。自動マスクはしません。";

    private static boolean readable(ConnectionDescriptor c) {
        ConnectionDescriptor.DecryptionStatus status = c.getDecryptionStatus();
        return c.getNumPayloadChunks() > 0 && (status == ConnectionDescriptor.DecryptionStatus.CLEARTEXT
                || status == ConnectionDescriptor.DecryptionStatus.DECRYPTED);
    }

    private static Spinner spinner(Context context, LinearLayout root, String... values) {
        Spinner s = new Spinner(context);
        ArrayAdapter<String> a = new ArrayAdapter<>(context, android.R.layout.simple_spinner_item, values);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        root.addView(s);
        return s;
    }
    private static CheckBox check(Context ctx, LinearLayout root, String label, boolean checked) {
        CheckBox b = new CheckBox(ctx);
        b.setText(label);
        b.setChecked(checked);
        root.addView(b);
        return b;
    }
    private static void label(Context ctx, LinearLayout root, String value) {
        TextView t = new TextView(ctx);
        t.setText(value);
        root.addView(t);
    }

    public static void choose(Context context, List<ConnectionDescriptor> source, Ready ready) {
        ConnectionsRegister register = CaptureService.getConnsRegister();
        if (register == null || CaptureService.isServiceActive()) {
            new AlertDialog.Builder(context).setMessage("記録を停止してから保存してください。")
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        if (source.isEmpty()) {
            new AlertDialog.Builder(context).setMessage("保存対象の通信がありません。")
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        ScrollView scroll = new ScrollView(context);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int)(20 * context.getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad/2, pad, pad/2);
        scroll.addView(root);
        int readableCount = 0;
        long captured = 0;
        for (ConnectionDescriptor c : source) {
            if (readable(c)) readableCount++;
            synchronized (c) {
                for (int i=0; i<c.getNumPayloadChunks(); i++) captured += c.getChunkLength(i);
            }
        }
        label(context, root, "対象 " + source.size() + "件 / 平文または復号済み " + readableCount
                + "件\n保持ペイロード合計 約 " + captured + " bytes（圧縮・符号化前）\n"
                + "対象の変更：一覧に戻って長押し・複数選択または絞り込み");
        CheckBox clearOnly = check(context, root, "平文・復号済みで本文取得済みの通信だけ", false);
        label(context, root, "保存項目");
        String[] names = {"アプリ名・パッケージ・UID","接続時刻","IP・ポート","プロトコル",
                "ドメイン・URL","通信量・パケット数","HTTPヘッダー（取得可能な場合）",
                "送信ペイロード","受信ペイロード"};
        CheckBox[] boxes = new CheckBox[names.length];
        for (int i=0; i<names.length; i++) boxes[i] = check(context,root,names[i],i<6);
        label(context, root, "形式");
        Spinner format = spinner(context, root, "CSV","JSON","JSONL");
        label(context, root, "本文エンコード");
        Spinner encoding = spinner(context, root, "Base64（バイナリ対応）","UTF-8（読めないデータはBase64）","16進数");
        label(context, root, "通信ごとの本文上限（送受信合計、符号化前）");
        Spinner limit = spinner(context,root,"64 KiB","1 MiB","8 MiB","無制限（保持済みの範囲）");
        limit.setSelection(1);
        CheckBox zip = check(context,root,"ZIP圧縮",false);
        label(context,root,HELP);
        AlertDialog dialog = new AlertDialog.Builder(context).setTitle("通信ログのエクスポート")
                .setView(scroll).setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton("保存先を選択",null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            List<ConnectionDescriptor> selected = new ArrayList<>();
            for (ConnectionDescriptor c : source) if (!clearOnly.isChecked() || readable(c)) selected.add(c);
            boolean[] fields = new boolean[boxes.length];
            boolean any = false;
            for (int i=0; i<boxes.length; i++) { fields[i]=boxes[i].isChecked(); any |= fields[i]; }
            if (!any || selected.isEmpty()) {
                android.widget.Toast.makeText(context,"保存項目・対象通信を選択してください",android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            if (CaptureService.isServiceActive() || CaptureService.getConnsRegister()!=register) {
                dialog.dismiss();
                android.widget.Toast.makeText(context,"記録が変更されました。選択し直してください。",android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            long[] limits = {65536L,1048576L,8388608L,Long.MAX_VALUE};
            Options o = new Options(selected,register,fields,format.getSelectedItemPosition(),
                    encoding.getSelectedItemPosition(),zip.isChecked(),limits[limit.getSelectedItemPosition()]);
            dialog.dismiss();
            ready.accept(o);
        }));
        dialog.show();
    }

    // CSV is one connection summary row plus one row per captured chunk, in capture order.
    // JSON/JSONL use the same records. Missing fields are absent in JSON and empty in CSV.
    private static final class Records {
        final BufferedWriter out;
        final Options opts;
        final List<String> columns = new ArrayList<>(Arrays.asList("record_type","connection_id",
                "decryption_status","capture_truncated","retained_chunks","export_status"));
        boolean first = true;
        Records(BufferedWriter out, Options opts) throws IOException {
            this.out=out; this.opts=opts;
            boolean[] f=opts.fields;
            if(f[0]) columns.addAll(Arrays.asList("app","package","uid"));
            if(f[1]) columns.addAll(Arrays.asList("first_seen_ms","last_seen_ms"));
            if(f[2]) columns.addAll(Arrays.asList("src_ip","src_port","dst_ip","dst_port"));
            if(f[3]) columns.addAll(Arrays.asList("ip_protocol","protocol"));
            if(f[4]) columns.addAll(Arrays.asList("host","url"));
            if(f[5]) columns.addAll(Arrays.asList("sent_bytes","received_bytes","sent_packets","received_packets"));
            if(f[6]||f[7]||f[8]) columns.addAll(Arrays.asList("chunk_index","direction","timestamp_ms",
                    "chunk_type","stream_id","captured_chunk_bytes","exported_bytes","chunk_truncated"));
            if(f[6]) columns.add("http_header");
            if(f[7]||f[8]) columns.addAll(Arrays.asList("payload_encoding","payload"));
            if(opts.format==0) csvRow(columns.toArray(new String[0]),false);
            else if(opts.format==1) out.write("[\n");
        }
        void csvRow(String[] values, boolean protect) throws IOException {
            for(int i=0;i<values.length;i++) {
                if(i>0) out.write(',');
                String v=values[i];
                if(protect && !v.isEmpty() && "=+-@\t\r\n".indexOf(v.charAt(0))>=0) v="'"+v;
                out.write('"'); out.write(v.replace("\"","\"\"")); out.write('"');
            }
            out.write("\r\n");
        }
        void record(Map<String,Object> values) throws IOException {
            if(opts.format==0) {
                String[] cells=new String[columns.size()];
                for(int i=0;i<cells.length;i++) {
                    Object v=values.get(columns.get(i));
                    cells[i]=v==null?"":String.valueOf(v);
                }
                csvRow(cells,true);
            } else {
                if(opts.format==1 && !first) out.write(",\n");
                out.write(new JSONObject(values).toString());
                if(opts.format==2) out.write('\n');
            }
            first=false;
        }
        void finish() throws IOException { if(opts.format==1) out.write("\n]\n"); out.flush(); }
    }
    private static Map<String,Object> base(ConnectionDescriptor c,String kind) {
        Map<String,Object> m=new LinkedHashMap<>();
        m.put("record_type",kind); m.put("connection_id",c.incr_id);
        return m;
    }
    private static void put(Map<String,Object> m,String k,Object v) { if(v!=null) m.put(k,v); }

    private static void verify(Options o) throws IOException {
        if(Thread.currentThread().isInterrupted() || CaptureService.isServiceActive()
                || CaptureService.getConnsRegister()!=o.register)
            throw new IOException("Capture changed or export cancelled");
    }

    // Only recognize an entire HTTP/1-style header starting at a known HTTP chunk boundary.
    private static String header(byte[] data,int size) {
        int n=Math.min(size,65536);
        for(int i=0;i+3<n;i++) {
            if(data[i]==13 && data[i+1]==10 && data[i+2]==13 && data[i+3]==10) {
                String h=new String(data,0,i+4,StandardCharsets.ISO_8859_1);
                if(h.startsWith("HTTP/") || h.matches("(?s)^[A-Z]+ [^\\r\\n]+ HTTP/[0-9.]+\\r\\n.*")) return h;
                return null;
            }
        }
        return null;
    }
    private static void payload(Map<String,Object> row,byte[] data,int size,int encoding) {
        byte[] b=size==data.length?data:Arrays.copyOf(data,size);
        if(encoding==1) {
            try {
                String s=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
                boolean printable=true;
                for(int i=0;i<s.length();i++) {
                    char ch=s.charAt(i);
                    if(Character.isISOControl(ch) && ch!='\r' && ch!='\n' && ch!='\t') { printable=false; break; }
                }
                if(printable) { row.put("payload_encoding","utf8"); row.put("payload",s); return; }
            } catch(java.nio.charset.CharacterCodingException ignored) {}
        } else if(encoding==2) {
            StringBuilder hex=new StringBuilder();
            final char[] digits="0123456789abcdef".toCharArray();
            for(byte value:b) { hex.append(digits[(value&255)>>>4]); hex.append(digits[value&15]); }
            row.put("payload_encoding","hex"); row.put("payload",hex.toString()); return;
        }
        row.put("payload_encoding","base64");
        row.put("payload",Base64.encodeToString(b,Base64.NO_WRAP));
    }

    public static void write(Context context, OutputStream stream, Options o) throws IOException {
        verify(o);
        try {
            if(o.zip) {
                try(ZipOutputStream zip=new ZipOutputStream(stream)) {
                    zip.putNextEntry(new ZipEntry("connections."+o.innerExtension()));
                    writeRecords(context,zip,o);
                    zip.closeEntry();
                }
            } else writeRecords(context,stream,o);
        } catch(RuntimeException e) { throw new IOException("Cannot export captured data",e); }
    }

    private static void writeRecords(Context context,OutputStream stream,Options o) throws IOException {
        Records records=new Records(new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8)),o);
        AppsResolver resolver=new AppsResolver(context);
        boolean[] f=o.fields;
        for(ConnectionDescriptor c:o.connections) {
            verify(o);
            Map<String,Object> m=base(c,"connection");
            m.put("decryption_status",c.getDecryptionStatus().name());
            m.put("capture_truncated",c.isPayloadTruncated());
            int count=c.getNumPayloadChunks();
            m.put("retained_chunks",count);
            m.put("export_status",count==0?"no_retained_payload":"metadata");
            if(f[0]) {
                AppDescriptor app=resolver.getAppByUid(c.uid,0);
                if(app!=null) { put(m,"app",app.getName()); put(m,"package",app.getPackageName()); }
                m.put("uid",c.uid);
            }
            if(f[1]) { m.put("first_seen_ms",c.first_seen); m.put("last_seen_ms",c.last_seen); }
            if(f[2]) { put(m,"src_ip",c.src_ip); m.put("src_port",c.src_port); put(m,"dst_ip",c.dst_ip); m.put("dst_port",c.dst_port); }
            if(f[3]) { m.put("ip_protocol",c.ipproto); put(m,"protocol",c.l7proto); }
            if(f[4]) { put(m,"host",c.info); put(m,"url",c.url); }
            if(f[5]) { m.put("sent_bytes",c.sent_bytes); m.put("received_bytes",c.rcvd_bytes);
                m.put("sent_packets",c.sent_pkts); m.put("received_packets",c.rcvd_pkts); }
            records.record(m);
            if(!(f[6]||f[7]||f[8])) continue;
            long remaining=o.limit;
            for(int i=0;i<count;i++) {
                verify(o);
                if(c.getNumPayloadChunks()<=i) {
                    Map<String,Object> missing=base(c,"chunk");
                    missing.put("chunk_index",i); missing.put("export_status","no_longer_retained");
                    records.record(missing); break;
                }
                boolean sent=c.isChunkSent(i);
                boolean wantPayload=sent?f[7]:f[8];
                boolean wantHeader=f[6] && c.getChunkType(i)==PayloadChunk.ChunkType.HTTP && readable(c);
                if(!wantPayload&&!wantHeader) continue;
                Map<String,Object> row=base(c,"chunk");
                row.put("chunk_index",i); row.put("direction",sent?"sent":"received");
                row.put("timestamp_ms",c.getChunkTimestamp(i)); row.put("chunk_type",c.getChunkType(i).name());
                int original=c.getChunkLength(i); row.put("captured_chunk_bytes",original);
                if(remaining<=0) {
                    row.put("export_status","limit_reached"); row.put("chunk_truncated",true);
                    records.record(row); break;
                }
                int cap=(int)Math.min(remaining,wantPayload?Integer.MAX_VALUE:65536);
                PayloadChunk chunk=c.readPayloadChunk(i,cap);
                if(chunk==null || chunk.payload==null) {
                    row.put("export_status","unavailable"); records.record(row); continue;
                }
                int size=Math.min(chunk.payload.length,cap);
                row.put("stream_id",chunk.stream_id);
                String h=wantHeader?header(chunk.payload,size):null;
                if(h!=null) row.put("http_header",h);
                if(wantPayload) payload(row,chunk.payload,size,o.encoding);
                int exported=wantPayload?size:(h!=null?h.length():0);
                row.put("exported_bytes",exported);
                row.put("chunk_truncated",wantPayload&&size<original);
                row.put("export_status",wantPayload?"captured":(h==null?"header_unavailable":"header_only"));
                remaining-=exported;
                records.record(row);
            }
        }
        verify(o);
        records.finish();
    }
}
