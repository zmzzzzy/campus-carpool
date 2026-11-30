import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 极简 SMTP 发信（隐式 TLS，465 端口），不引第三方库。
 * QQ 邮箱：smtp.qq.com:465，密码用「SMTP 授权码」，不是登录密码。
 */
public class Mail {
    private final String host, user, pass;
    private final int port;

    public Mail(String host, int port, String user, String pass) {
        this.host = host; this.port = port; this.user = user; this.pass = pass;
    }

    public void send(String to, String subject, String text) throws IOException {
        try (SSLSocket sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, port)) {
            sock.setSoTimeout(15000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));

            expect(in, "220");
            cmd(out, in, "EHLO carpool", "250");
            cmd(out, in, "AUTH LOGIN", "334");
            cmd(out, in, Base64.getEncoder().encodeToString(user.getBytes(StandardCharsets.UTF_8)), "334");
            cmd(out, in, Base64.getEncoder().encodeToString(pass.getBytes(StandardCharsets.UTF_8)), "235");
            cmd(out, in, "MAIL FROM:<" + user + ">", "250");
            cmd(out, in, "RCPT TO:<" + to + ">", "250");
            cmd(out, in, "DATA", "354");

            String body = base64(text);
            String msg = "From: =?UTF-8?B?" + b64(subjectName()) + "?= <" + user + ">\r\n"
                    + "To: <" + to + ">\r\n"
                    + "Subject: =?UTF-8?B?" + b64(subject) + "?=\r\n"
                    + "MIME-Version: 1.0\r\n"
                    + "Content-Type: text/plain; charset=UTF-8\r\n"
                    + "Content-Transfer-Encoding: base64\r\n"
                    + "\r\n" + body + "\r\n.\r\n";
            out.write(msg);
            out.flush();
            expect(in, "250");
            cmd(out, in, "QUIT", "221");
        }
    }

    private String subjectName() { return "校园拼车"; }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    /** 正文 base64，每 76 字符一行 */
    private static String base64(String text) {
        String raw = b64(text);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i += 76) {
            sb.append(raw, i, Math.min(raw.length(), i + 76)).append("\r\n");
        }
        return sb.toString();
    }

    private void cmd(BufferedWriter out, BufferedReader in, String line, String want) throws IOException {
        out.write(line + "\r\n");
        out.flush();
        expect(in, want);
    }

    private void expect(BufferedReader in, String code) throws IOException {
        String line;
        while ((line = in.readLine()) != null) {
            if (line.length() >= 3 && line.startsWith(code)) return;
            if (line.length() > 3 && line.charAt(3) == '-') continue;   // 多行响应
            if (line.length() >= 3 && line.charAt(0) == '5') throw new IOException("SMTP: " + line);
            return;   // 其他响应交给上层
        }
        throw new IOException("SMTP 连接断开");
    }
}
