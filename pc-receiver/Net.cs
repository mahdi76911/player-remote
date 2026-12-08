// Wi-Fi side of the receiver:
//   WebServer  (TCP 8765)  serves the browser remote (iPhone / any phone) and its small JSON API
//   LineServer (TCP 8766)  same line protocol as Bluetooth, for the Android app over Wi-Fi
//   Discovery  (UDP 8767)  answers "BTREMOTE?" broadcasts so the Android app can find this PC
// Everything except the page itself requires the pairing code (Settings.Token).

using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

namespace BtRemote
{
    /// <summary>Pairing code and the browser remote's key overrides, in %APPDATA%\BTRemote\settings.txt.</summary>
    static class Settings
    {
        static readonly string FilePath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "BTRemote", "settings.txt");
        static readonly Dictionary<string, string> values = new Dictionary<string, string>();
        static readonly object gate = new object();

        static Settings()
        {
            try
            {
                foreach (var line in File.ReadAllLines(FilePath, Encoding.UTF8))
                {
                    int eq = line.IndexOf('=');
                    if (eq > 0) values[line.Substring(0, eq)] = line.Substring(eq + 1);
                }
            }
            catch (IOException) { }
            if (!values.ContainsKey("token")) NewToken();
        }

        public static string PcName { get { return Environment.MachineName; } }

        public static string Token { get { lock (gate) return values["token"]; } }

        /// <summary>"K7QM3XPA" → "K7QM-3XPA"</summary>
        public static string PrettyToken { get { string t = Token; return t.Substring(0, 4) + "-" + t.Substring(4); } }

        public static void NewToken()
        {
            const string alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O, 1/I
            var bytes = new byte[8];
            using (var rng = new RNGCryptoServiceProvider()) rng.GetBytes(bytes);
            var sb = new StringBuilder();
            foreach (byte b in bytes) sb.Append(alphabet[b % alphabet.Length]);
            lock (gate)
            {
                values["token"] = sb.ToString();
                Save();
            }
        }

        public static bool CheckToken(string candidate)
        {
            if (candidate == null) return false;
            string c = candidate.Replace("-", "").Replace(" ", "").Trim().ToUpperInvariant();
            string t = Token;
            if (c.Length != t.Length) return false;
            int diff = 0;
            for (int i = 0; i < t.Length; i++) diff |= c[i] ^ t[i];
            return diff == 0;
        }

        /// <summary>Key overrides as "profile.action" → shortcut text ("" = unassigned).</summary>
        public static Dictionary<string, string> Keys()
        {
            var result = new Dictionary<string, string>();
            lock (gate)
                foreach (var kv in values)
                    if (kv.Key.StartsWith("key.")) result[kv.Key.Substring(4)] = kv.Value;
            return result;
        }

        /// <summary>text == null removes the override (back to the default).</summary>
        public static void SetKey(string id, string text)
        {
            lock (gate)
            {
                if (text == null) values.Remove("key." + id);
                else values["key." + id] = text;
                Save();
            }
        }

        static void Save()
        {
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(FilePath));
                var lines = new List<string>();
                foreach (var kv in values) lines.Add(kv.Key + "=" + kv.Value);
                File.WriteAllLines(FilePath, lines.ToArray(), Encoding.UTF8);
            }
            catch (IOException e) { Hub.Log("Couldn't save settings: " + e.Message); }
        }

        /// <summary>IPv4 addresses phones can reach: adapters that are up and have a gateway first.</summary>
        public static List<string> LanAddresses()
        {
            var withGateway = new List<string>();
            var others = new List<string>();
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback || ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;
                var props = ni.GetIPProperties();
                bool gateway = false;
                foreach (var g in props.GatewayAddresses)
                    if (g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)) gateway = true;
                foreach (var a in props.UnicastAddresses)
                {
                    if (a.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    string ip = a.Address.ToString();
                    if (ip.StartsWith("169.254.")) continue;
                    (gateway ? withGateway : others).Add(ip);
                }
            }
            withGateway.AddRange(others);
            return withGateway;
        }
    }

    /// <summary>Inbound firewall rule for this exe, so phones can reach the Wi-Fi ports.</summary>
    static class Firewall
    {
        const string RuleName = "Player Remote";

        static int Netsh(string args, bool elevated)
        {
            var psi = new System.Diagnostics.ProcessStartInfo(elevated ? "cmd.exe" : "netsh.exe", elevated ? "/c " + args : args)
            {
                UseShellExecute = elevated,
                CreateNoWindow = true,
                WindowStyle = System.Diagnostics.ProcessWindowStyle.Hidden
            };
            if (elevated) psi.Verb = "runas";
            else psi.RedirectStandardOutput = true;
            using (var p = System.Diagnostics.Process.Start(psi))
            {
                if (!elevated) p.StandardOutput.ReadToEnd();
                p.WaitForExit(15000);
                return p.HasExited ? p.ExitCode : -1;
            }
        }

        public static bool IsAllowed()
        {
            try { return Netsh("advfirewall firewall show rule name=\"" + RuleName + "\"", false) == 0; }
            catch (Exception) { return false; }
        }

        /// <summary>Shows the UAC prompt; false if the user said no.</summary>
        public static bool Allow()
        {
            string exe = System.Windows.Forms.Application.ExecutablePath;
            string cmd = "netsh advfirewall firewall delete rule name=\"" + RuleName + "\" >nul & " +
                         "netsh advfirewall firewall delete rule name=\"BT Remote Receiver\" >nul & " + // name before 1.0
                         "netsh advfirewall firewall delete rule name=\"BTRemoteReceiver.exe\" >nul & " +
                         "netsh advfirewall firewall add rule name=\"" + RuleName + "\" dir=in action=allow enable=yes " +
                         "profile=private,public program=\"" + exe + "\"";
            try { Netsh(cmd, true); }
            catch (System.ComponentModel.Win32Exception) { return false; } // UAC cancelled
            bool ok = IsAllowed();
            Hub.Log(ok ? "Firewall rule added" : "Firewall rule not added");
            return ok;
        }
    }

    /// <summary>Counts wrong pairing codes per address and blocks guessing.</summary>
    static class Guard
    {
        static readonly Dictionary<string, int> failures = new Dictionary<string, int>();
        static readonly Dictionary<string, DateTime> blocked = new Dictionary<string, DateTime>();

        public static bool IsBlocked(IPAddress ip)
        {
            lock (failures)
            {
                DateTime until;
                return blocked.TryGetValue(ip.ToString(), out until) && until > DateTime.Now;
            }
        }

        public static void Failed(IPAddress ip)
        {
            string k = ip.ToString();
            lock (failures)
            {
                int n;
                failures.TryGetValue(k, out n);
                failures[k] = ++n;
                if (n >= 10)
                {
                    blocked[k] = DateTime.Now.AddMinutes(1);
                    failures[k] = 0;
                    Hub.Log("Too many wrong codes from " + k + ", blocking for a minute");
                }
            }
        }
    }

    class HttpRequest
    {
        public string Method, Path;
        public readonly Dictionary<string, string> Headers = new Dictionary<string, string>();
        public string Body = "";
        public bool KeepAlive = true;

        public string Header(string name)
        {
            string v;
            return Headers.TryGetValue(name, out v) ? v : null;
        }

        /// <summary>Reads one request; null when the client closed the connection.</summary>
        public static HttpRequest Read(Stream s)
        {
            var head = new StringBuilder();
            int b, matched = 0;
            while (matched < 4)
            {
                b = s.ReadByte();
                if (b < 0) return null;
                head.Append((char)b);
                matched = (b == '\r' || b == '\n') && "\r\n\r\n"[matched] == b ? matched + 1 : (b == '\r' ? 1 : 0);
                if (head.Length > 16384) throw new IOException("header too large");
            }
            string[] lines = head.ToString().Split(new[] { "\r\n" }, StringSplitOptions.None);
            string[] first = lines[0].Split(' ');
            if (first.Length < 3) throw new IOException("bad request line");
            var req = new HttpRequest { Method = first[0], Path = first[1].Split('?')[0] };
            for (int i = 1; i < lines.Length; i++)
            {
                int colon = lines[i].IndexOf(':');
                if (colon > 0) req.Headers[lines[i].Substring(0, colon).Trim().ToLowerInvariant()] = lines[i].Substring(colon + 1).Trim();
            }
            string conn = req.Header("connection");
            req.KeepAlive = first[2] == "HTTP/1.1" ? !"close".Equals(conn, StringComparison.OrdinalIgnoreCase)
                                                    : "keep-alive".Equals(conn, StringComparison.OrdinalIgnoreCase);
            int length;
            if (int.TryParse(req.Header("content-length"), out length) && length > 0)
            {
                if (length > 65536) throw new IOException("body too large");
                var body = new byte[length];
                int read = 0;
                while (read < length)
                {
                    int n = s.Read(body, read, length - read);
                    if (n <= 0) return null;
                    read += n;
                }
                req.Body = Encoding.UTF8.GetString(body);
            }
            return req;
        }
    }

    class HttpResponse
    {
        public int Status = 200;
        public string ContentType = "text/plain; charset=utf-8";
        public byte[] Body = new byte[0];

        public static HttpResponse Text(int status, string text)
        {
            return new HttpResponse { Status = status, Body = Encoding.UTF8.GetBytes(text) };
        }

        public static HttpResponse Of(string contentType, byte[] body)
        {
            return new HttpResponse { ContentType = contentType, Body = body };
        }

        public void Write(Stream s, bool keepAlive)
        {
            string reason = Status == 200 ? "OK" : Status == 204 ? "No Content" : Status == 303 ? "See Other"
                          : Status == 401 ? "Unauthorized" : Status == 403 ? "Forbidden" : Status == 404 ? "Not Found"
                          : Status == 429 ? "Too Many Requests" : "Bad Request";
            var head = new StringBuilder();
            head.Append("HTTP/1.1 ").Append(Status).Append(' ').Append(reason).Append("\r\n");
            head.Append("Content-Type: ").Append(ContentType).Append("\r\n");
            head.Append("Content-Length: ").Append(Body.Length).Append("\r\n");
            head.Append("Cache-Control: no-store\r\n");
            head.Append("X-Content-Type-Options: nosniff\r\n");
            head.Append(keepAlive ? "Connection: keep-alive\r\n" : "Connection: close\r\n");
            head.Append("\r\n");
            byte[] h = Encoding.ASCII.GetBytes(head.ToString());
            s.Write(h, 0, h.Length);
            s.Write(Body, 0, Body.Length);
            s.Flush();
        }
    }

    /// <summary>Serves the browser remote. /connect (QR code page) only answers on this PC.</summary>
    class WebServer
    {
        public const int Port = 8765;

        static readonly Regex KeyId = new Regex(@"^[01]\.[a-z_]{1,20}$");
        TcpListener listener;
        volatile bool running = true;
        readonly HashSet<string> greeted = new HashSet<string>();
        byte[] icon;

        public void Start()
        {
            listener = new TcpListener(IPAddress.Any, Port);
            listener.Start();
            icon = TrayApp.IconPng(180);
            new Thread(AcceptLoop) { IsBackground = true, Name = "web" }.Start();
            Hub.Log("Web remote on port " + Port);
        }

        public void Stop()
        {
            running = false;
            try { listener.Stop(); } catch { }
        }

        void AcceptLoop()
        {
            while (running)
            {
                TcpClient client;
                try { client = listener.AcceptTcpClient(); }
                catch (SocketException) { if (!running) return; Thread.Sleep(200); continue; }
                catch (ObjectDisposedException) { return; }
                ThreadPool.QueueUserWorkItem(delegate { Serve(client); });
            }
        }

        void Serve(TcpClient client)
        {
            using (client)
            {
                try
                {
                    client.NoDelay = true;
                    var stream = client.GetStream();
                    stream.ReadTimeout = 60000;
                    var ip = ((IPEndPoint)client.Client.RemoteEndPoint).Address;
                    if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
                    while (running)
                    {
                        var req = HttpRequest.Read(stream);
                        if (req == null) return;
                        HttpResponse resp;
                        try { resp = Handle(req, ip); }
                        catch (Exception e) { Hub.Log("Web error: " + e); resp = HttpResponse.Text(400, "error"); }
                        resp.Write(stream, req.KeepAlive);
                        if (!req.KeepAlive) return;
                    }
                }
                catch (IOException) { }
                catch (ObjectDisposedException) { }
            }
        }

        /// <summary>Local pages must be opened on this PC as localhost (also blocks DNS-rebinding tricks).</summary>
        static bool IsLocal(HttpRequest req, IPAddress ip)
        {
            string host = req.Header("host") ?? "";
            return IPAddress.IsLoopback(ip) && (host == "localhost:" + Port || host == "127.0.0.1:" + Port);
        }

        HttpResponse Handle(HttpRequest req, IPAddress ip)
        {
            string path = req.Path;
            if (req.Method == "GET")
            {
                if (path == "/" || path == "/index.html") return HttpResponse.Of("text/html; charset=utf-8", Resource("remote.html"));
                if (path == "/icon.png") return HttpResponse.Of("image/png", icon);
                if (path == "/connect" || path == "/qrcode.js")
                {
                    if (!IsLocal(req, ip)) return HttpResponse.Text(403, "Open this page on the PC itself.");
                    if (path == "/qrcode.js") return HttpResponse.Of("text/javascript; charset=utf-8", Resource("qrcode.js"));
                    return HttpResponse.Of("text/html; charset=utf-8", ConnectPage());
                }
                return HttpResponse.Text(404, "not found");
            }
            if (req.Method != "POST") return HttpResponse.Text(400, "bad method");

            if (path == "/connect/newcode")
            {
                // A custom header can't be sent cross-site without a CORS preflight, which we never approve.
                if (!IsLocal(req, ip) || req.Header("x-local") != "1") return HttpResponse.Text(403, "forbidden");
                Settings.NewToken();
                Hub.Log("New pairing code");
                return HttpResponse.Text(204, "");
            }
            if (path == "/connect/firewall")
            {
                if (!IsLocal(req, ip) || req.Header("x-local") != "1") return HttpResponse.Text(403, "forbidden");
                return Firewall.Allow() ? HttpResponse.Text(204, "") : HttpResponse.Text(400, "not allowed");
            }

            if (Guard.IsBlocked(ip)) return HttpResponse.Text(429, "Too many wrong codes. Wait a minute.");
            if (!Settings.CheckToken(req.Header("x-key")))
            {
                Guard.Failed(ip);
                return HttpResponse.Text(401, "wrong code");
            }

            switch (path)
            {
                case "/api/hello":
                    lock (greeted)
                        if (greeted.Add(ip.ToString())) Hub.Notify("Connected: " + DeviceKind(req.Header("user-agent")) + " (Web, " + ip + ")");
                    return HttpResponse.Of("application/json; charset=utf-8", Encoding.UTF8.GetBytes(HelloJson()));
                case "/api/cmd":
                    foreach (var line in req.Body.Split('\n'))
                        if (line.Trim().Length > 0) Hub.Execute(line);
                    return HttpResponse.Text(204, "");
                case "/api/key":
                    // "set\t<profile.action>\t<text>" or "reset\t<profile.action>"
                    string[] p = req.Body.Split('\t');
                    if (p.Length >= 2 && KeyId.IsMatch(p[1]))
                    {
                        if (p[0] == "reset") { Settings.SetKey(p[1], null); return HttpResponse.Text(204, ""); }
                        if (p[0] == "set" && p.Length == 3 && p[2].Length <= 40 && p[2].IndexOfAny(new[] { '\r', '\n' }) < 0)
                        {
                            Settings.SetKey(p[1], p[2]);
                            return HttpResponse.Text(204, "");
                        }
                    }
                    return HttpResponse.Text(400, "bad key");
            }
            return HttpResponse.Text(404, "not found");
        }

        /// <summary>Browsers don't reveal a device name, only its kind.</summary>
        static string DeviceKind(string ua)
        {
            ua = ua ?? "";
            if (ua.Contains("iPhone")) return "iPhone";
            if (ua.Contains("iPad") || (ua.Contains("Macintosh") && ua.Contains("Mobile"))) return "iPad";
            if (ua.Contains("Android")) return "Android";
            if (ua.Contains("Windows")) return "Windows PC";
            if (ua.Contains("Mac OS")) return "Mac";
            return "Browser";
        }

        static string HelloJson()
        {
            var sb = new StringBuilder("{\"name\":").Append(Json(Settings.PcName)).Append(",\"keys\":{");
            bool first = true;
            foreach (var kv in Settings.Keys())
            {
                if (!first) sb.Append(',');
                sb.Append(Json(kv.Key)).Append(':').Append(Json(kv.Value));
                first = false;
            }
            return sb.Append("}}").ToString();
        }

        static byte[] ConnectPage()
        {
            var sb = new StringBuilder("{\"name\":").Append(Json(Settings.PcName))
                .Append(",\"code\":").Append(Json(Settings.PrettyToken))
                .Append(",\"token\":").Append(Json(Settings.Token))
                .Append(",\"port\":").Append(Port)
                .Append(",\"firewall\":").Append(Firewall.IsAllowed() ? "true" : "false")
                .Append(",\"addresses\":[");
            var ips = Settings.LanAddresses();
            for (int i = 0; i < ips.Count; i++) sb.Append(i > 0 ? "," : "").Append(Json(ips[i]));
            sb.Append("]}");
            string html = Encoding.UTF8.GetString(Resource("connect.html"));
            return Encoding.UTF8.GetBytes(html.Replace("/*DATA*/null", sb.ToString()));
        }

        static string Json(string s)
        {
            var sb = new StringBuilder("\"");
            foreach (char c in s)
            {
                if (c == '"' || c == '\\') sb.Append('\\').Append(c);
                else if (c < 0x20 || c == '<' || c == '>' || c == '&') sb.Append("\\u").Append(((int)c).ToString("x4"));
                else sb.Append(c);
            }
            return sb.Append('"').ToString();
        }

        static byte[] Resource(string name)
        {
            using (var s = Assembly.GetExecutingAssembly().GetManifestResourceStream(name))
            using (var m = new MemoryStream())
            {
                s.CopyTo(m);
                return m.ToArray();
            }
        }
    }

    /// <summary>Android app over Wi-Fi: "HELLO &lt;code&gt;" then the same lines as Bluetooth. "PING" keeps it alive.</summary>
    class LineServer
    {
        public const int Port = 8766;

        TcpListener listener;
        volatile bool running = true;

        public void Start()
        {
            listener = new TcpListener(IPAddress.Any, Port);
            listener.Start();
            new Thread(AcceptLoop) { IsBackground = true, Name = "wifi-lines" }.Start();
            Hub.Log("Wi-Fi remote on port " + Port);
        }

        public void Stop()
        {
            running = false;
            try { listener.Stop(); } catch { }
        }

        void AcceptLoop()
        {
            while (running)
            {
                TcpClient client;
                try { client = listener.AcceptTcpClient(); }
                catch (SocketException) { if (!running) return; Thread.Sleep(200); continue; }
                catch (ObjectDisposedException) { return; }
                new Thread(() => Serve(client)) { IsBackground = true, Name = "wifi-client" }.Start();
            }
        }

        static void Serve(TcpClient client)
        {
            var ip = ((IPEndPoint)client.Client.RemoteEndPoint).Address;
            if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
            PhoneLink phone = null;
            using (client)
            {
                try
                {
                    client.NoDelay = true;
                    var stream = client.GetStream();
                    stream.ReadTimeout = 5000;
                    var reader = new StreamReader(stream, new UTF8Encoding(false));
                    var writer = new StreamWriter(stream, new UTF8Encoding(false)) { NewLine = "\n", AutoFlush = true };

                    string hello = reader.ReadLine();
                    if (Guard.IsBlocked(ip) || hello == null || !hello.StartsWith("HELLO ") || !Settings.CheckToken(hello.Substring(6)))
                    {
                        if (hello != null) Guard.Failed(ip);
                        writer.WriteLine("DENIED");
                        return;
                    }
                    writer.WriteLine("OK " + Settings.PcName);

                    stream.ReadTimeout = 45000; // the app pings every 15 s; silence means it's gone
                    phone = new PhoneLink(ip.ToString(), "Wi-Fi");
                    string line;
                    while ((line = reader.ReadLine()) != null)
                        if (!phone.Handle(line)) Hub.Execute(line);
                }
                catch (IOException) { }
                catch (ObjectDisposedException) { }
                finally
                {
                    if (phone != null) phone.Dispose();
                }
            }
        }
    }

    /// <summary>Replies to "BTREMOTE?" with "BTREMOTE 1 &lt;line port&gt; &lt;web port&gt; &lt;pc name&gt;".</summary>
    class Discovery
    {
        public const int Port = 8767;

        UdpClient udp;
        volatile bool running = true;

        public void Start()
        {
            udp = new UdpClient(new IPEndPoint(IPAddress.Any, Port));
            new Thread(Loop) { IsBackground = true, Name = "discovery" }.Start();
        }

        public void Stop()
        {
            running = false;
            try { udp.Close(); } catch { }
        }

        void Loop()
        {
            byte[] reply = Encoding.UTF8.GetBytes("BTREMOTE 1 " + LineServer.Port + " " + WebServer.Port + " " + Settings.PcName);
            while (running)
            {
                try
                {
                    var from = new IPEndPoint(IPAddress.Any, 0);
                    byte[] data = udp.Receive(ref from);
                    if (Encoding.ASCII.GetString(data).Trim() == "BTREMOTE?") udp.Send(reply, reply.Length, from);
                }
                catch (SocketException) { if (!running) return; }
                catch (ObjectDisposedException) { return; }
            }
        }
    }
}
