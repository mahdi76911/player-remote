// Player Remote: tray app that takes commands from the phone and presses the matching keys.
//   Bluetooth (this file)  – for the Android app on phones that can't act as a Bluetooth keyboard
//   Wi-Fi (Net.cs)         – browser remote for iPhone / any phone, and the Android app's Wi-Fi mode
//
// Protocol (one command per line, numbers are HID usage codes):
//   K <modifiers> <keyboard usage>    e.g. "K 4 79" = Alt+Right
//   M <consumer usage>                e.g. "M 233"  = Volume up
//
// Build with the compiler that ships with Windows: see build_receiver.cmd

using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: System.Reflection.AssemblyTitle("Player Remote")]
[assembly: System.Reflection.AssemblyProduct("Player Remote")]
[assembly: System.Reflection.AssemblyVersion("1.2.0.0")]

namespace BtRemote
{
    static class Program
    {
        [STAThread]
        static void Main()
        {
            bool first;
            using (new Mutex(true, "BtRemoteReceiver", out first))
            {
                if (!first)
                {
                    // Already running: starting it again just opens the QR code page.
                    TrayApp.OpenConnectPage();
                    return;
                }
                Application.EnableVisualStyles();
                Application.Run(new TrayApp());
            }
        }
    }

    /// <summary>Shared status of all connections, the log, and command execution.</summary>
    static class Hub
    {
        public static event Action Changed;
        public static event Action<string> Notice;

        static readonly List<string> links = new List<string>();
        static string bluetooth = "Bluetooth: starting…";

        public static string Status
        {
            get { lock (links) return links.Count == 0 ? "Waiting for phone…" : "Connected: " + string.Join(", ", links.ToArray()); }
        }

        public static string BluetoothStatus { get { lock (links) return bluetooth; } }

        public static void SetBluetoothStatus(string text)
        {
            lock (links) bluetooth = text;
            Log(text);
            Raise();
        }

        public static void Add(string label)
        {
            lock (links) links.Add(label);
            Log("+ " + label);
            Raise();
        }

        public static void Rename(string from, string to)
        {
            lock (links)
            {
                int i = links.IndexOf(from);
                if (i >= 0) links[i] = to;
            }
            Raise();
        }

        public static void Remove(string label)
        {
            lock (links) links.Remove(label);
            Log("- " + label);
            Raise();
        }

        public static void Notify(string text)
        {
            Log(text);
            var h = Notice;
            if (h != null) h(text);
        }

        static void Raise()
        {
            var h = Changed;
            if (h != null) h();
        }

        public static void Execute(string line)
        {
            Log("> " + line);
            string[] p = line.Trim().Split(' ');
            int a, b;
            if (p.Length == 3 && p[0] == "K" && int.TryParse(p[1], out a) && int.TryParse(p[2], out b)) Keys.Press(a, b);
            else if (p.Length == 2 && p[0] == "M" && int.TryParse(p[1], out a)) Keys.Media(a);
        }

        static readonly string LogPath = Path.Combine(Path.GetTempPath(), "PlayerRemote.log");
        static readonly object logGate = new object();

        public static void ResetLog()
        {
            try { File.Delete(LogPath); } catch { }
        }

        public static void Log(string text)
        {
            lock (logGate)
                try { File.AppendAllText(LogPath, DateTime.Now.ToString("HH:mm:ss ") + text + Environment.NewLine, Encoding.UTF8); } catch { }
        }
    }

    /// <summary>
    /// One connected phone in the tray's status. The app sends "NAME My Phone" right after connecting;
    /// until then (or for older apps) the fallback label is used.
    /// </summary>
    class PhoneLink : IDisposable
    {
        readonly string kind;
        readonly System.Threading.Timer announceLater;
        readonly object gate = new object();
        string label;
        bool announced;

        public PhoneLink(string fallback, string kind)
        {
            this.kind = kind;
            label = Shorten(fallback) + " (" + kind + ")";
            Hub.Add(label);
            announceLater = new System.Threading.Timer(delegate { Announce(); }, null, 1500, Timeout.Infinite);
        }

        /// <summary>Handles link-level lines (NAME, PING); false for player commands.</summary>
        public bool Handle(string line)
        {
            if (line == "PING") return true;
            if (!line.StartsWith("NAME ")) return false;
            string name = Shorten(line.Substring(5));
            if (name.Length > 0)
                lock (gate)
                {
                    string next = name + " (" + kind + ")";
                    Hub.Rename(label, next);
                    label = next;
                }
            Announce();
            return true;
        }

        void Announce()
        {
            string text;
            lock (gate)
            {
                if (announced) return;
                announced = true;
                text = "Connected: " + label;
            }
            Hub.Notify(text);
        }

        static string Shorten(string s)
        {
            var sb = new StringBuilder();
            foreach (char c in s) if (!char.IsControl(c)) sb.Append(c);
            string r = sb.ToString().Trim();
            return r.Length > 32 ? r.Substring(0, 30) + "…" : r;
        }

        public void Dispose()
        {
            announceLater.Dispose();
            lock (gate) Hub.Remove(label);
        }
    }

    class TrayApp : ApplicationContext
    {
        const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
        const string RunName = "Player Remote";
        const string OldRunName = "BT Remote Receiver"; // before the rename

        /// <summary>Moves "Start with Windows" from the old exe name to this one.</summary>
        static void MigrateStartup()
        {
            using (var key = Registry.CurrentUser.CreateSubKey(RunKey))
            {
                if (key.GetValue(OldRunName) == null) return;
                key.DeleteValue(OldRunName, false);
                key.SetValue(RunName, "\"" + Application.ExecutablePath + "\"");
            }
        }

        readonly NotifyIcon tray;
        readonly ToolStripMenuItem statusItem, bluetoothItem;
        readonly SynchronizationContext ui = new WindowsFormsSynchronizationContext();
        readonly BluetoothServer bluetooth = new BluetoothServer();
        readonly WebServer web = new WebServer();
        readonly LineServer lines = new LineServer();
        readonly Discovery discovery = new Discovery();

        public TrayApp()
        {
            Hub.ResetLog();
            statusItem = new ToolStripMenuItem(Hub.Status) { Enabled = false };
            bluetoothItem = new ToolStripMenuItem(Hub.BluetoothStatus) { Enabled = false };

            var connect = new ToolStripMenuItem("Connect a phone…", null, delegate { OpenConnectPage(); });
            connect.Font = new Font(connect.Font, FontStyle.Bold);

            MigrateStartup();
            var startup = new ToolStripMenuItem("Start with Windows") { CheckOnClick = true, Checked = IsStartup() };
            startup.CheckedChanged += delegate { SetStartup(startup.Checked); };

            var menu = new ContextMenuStrip();
            menu.Items.Add(statusItem);
            menu.Items.Add(bluetoothItem);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add(connect);
            menu.Items.Add("Allow through Windows Firewall…", null, delegate
            {
                if (Firewall.Allow()) tray.ShowBalloonTip(2000, "Player Remote", "Phones on your network can now connect.", ToolTipIcon.None);
            });
            menu.Items.Add(startup);
            menu.Items.Add("Exit", null, delegate { Quit(); });

            tray = new NotifyIcon { Icon = Icon.FromHandle(IconBitmap(32, true).GetHicon()), Text = "Player Remote", ContextMenuStrip = menu, Visible = true };
            tray.DoubleClick += delegate { OpenConnectPage(); };

            Hub.Changed += () => ui.Post(delegate { ShowStatus(); }, null);
            Hub.Notice += text => ui.Post(delegate { tray.ShowBalloonTip(2000, "Player Remote", text, ToolTipIcon.None); }, null);

            TryStart("Wi-Fi remote", web.Start);
            TryStart("Wi-Fi remote", lines.Start);
            TryStart("Wi-Fi discovery", discovery.Start);
            new Thread(bluetooth.Run) { IsBackground = true, Name = "bt-server" }.Start();
        }

        static void TryStart(string what, Action start)
        {
            try { start(); }
            catch (SocketException e) { Hub.Notify(what + " couldn't start: " + e.Message); }
        }

        void ShowStatus()
        {
            string status = Hub.Status;
            statusItem.Text = status;
            bluetoothItem.Text = Hub.BluetoothStatus;
            string tip = "Player Remote – " + status;
            tray.Text = tip.Length > 63 ? tip.Substring(0, 60) + "…" : tip;
        }

        public static void OpenConnectPage()
        {
            try { Process.Start("http://localhost:" + WebServer.Port + "/connect"); }
            catch (Exception e) { MessageBox.Show("Couldn't open the browser: " + e.Message, "Player Remote"); }
        }

        void Quit()
        {
            bluetooth.Stop();
            web.Stop();
            lines.Stop();
            discovery.Stop();
            tray.Visible = false;
            tray.Dispose();
            ExitThread();
        }

        static bool IsStartup()
        {
            using (var key = Registry.CurrentUser.OpenSubKey(RunKey))
                return key != null && key.GetValue(RunName) != null;
        }

        static void SetStartup(bool on)
        {
            using (var key = Registry.CurrentUser.CreateSubKey(RunKey))
            {
                if (on) key.SetValue(RunName, "\"" + Application.ExecutablePath + "\"");
                else key.DeleteValue(RunName, false);
            }
        }

        /// <summary>
        /// Blue disc. receiver: a screen, for the tray (same as receiver.ico).
        /// Otherwise play/pause on a dark background, like the phone app, for the web remote.
        /// </summary>
        static Bitmap IconBitmap(int size, bool receiver)
        {
            var bmp = new Bitmap(size, size);
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                g.Clear(receiver ? Color.Transparent : Color.FromArgb(0x0E, 0x0F, 0x13));
                g.ScaleTransform(size / 32f, size / 32f);
                float inset = receiver ? 1 : 5;
                using (var blue = new SolidBrush(Color.FromArgb(0x3B, 0x9D, 0xFF)))
                using (var dark = new SolidBrush(Color.FromArgb(0x06, 0x12, 0x1F)))
                {
                    g.FillEllipse(blue, inset, inset, 32 - 2 * inset, 32 - 2 * inset);
                    if (receiver)
                    {
                        g.FillRectangle(dark, 7, 9, 18, 12.5f);
                        g.FillPolygon(blue, new[] { new PointF(13.5f, 11.6f), new PointF(13.5f, 18.9f), new PointF(19.5f, 15.25f) });
                        g.FillRectangle(dark, 12, 23, 8, 1.8f);
                    }
                    else
                    {
                        g.FillPolygon(dark, new[] { new PointF(8, 11), new PointF(8, 21), new PointF(15, 16) });
                        g.FillRectangle(dark, 17, 11, 2.6f, 10);
                        g.FillRectangle(dark, 21.4f, 11, 2.6f, 10);
                    }
                }
            }
            return bmp;
        }

        /// <summary>Home-screen icon for the browser remote.</summary>
        public static byte[] IconPng(int size)
        {
            using (var bmp = IconBitmap(size, false))
            using (var m = new MemoryStream())
            {
                bmp.Save(m, ImageFormat.Png);
                return m.ToArray();
            }
        }
    }

    /// <summary>Listens on Bluetooth RFCOMM, advertises itself via SDP, and runs incoming commands.</summary>
    class BluetoothServer
    {
        /// <summary>Must match Remote.RECEIVER_UUID in the Android app.</summary>
        public static readonly Guid ServiceId = new Guid("6b9f1a2e-4c3d-4e8a-9b7c-2f5d8e1a0c47");

        volatile bool running = true;
        Socket listener, client;
        Sdp.Registration sdp;

        public void Run()
        {
            while (running)
            {
                try
                {
                    Listen();
                }
                catch (Exception e)
                {
                    if (!running) return;
                    Hub.SetBluetoothStatus("Bluetooth: not available, retrying");
                    Hub.Log(e.ToString());
                    Cleanup();
                    Thread.Sleep(5000);
                }
            }
        }

        void Listen()
        {
            listener = new Socket((AddressFamily)BthEndPoint.AF_BTH, SocketType.Stream, (ProtocolType)BthEndPoint.BTHPROTO_RFCOMM);
            // SO_BTH_AUTHENTICATE: only devices paired with this PC may connect.
            listener.SetSocketOption((SocketOptionLevel)BthEndPoint.SOL_RFCOMM, (SocketOptionName)BthEndPoint.SO_BTH_AUTHENTICATE, true);
            listener.Bind(new BthEndPoint(0, Guid.Empty, BthEndPoint.BT_PORT_ANY));
            listener.Listen(1);
            var local = (BthEndPoint)listener.LocalEndPoint;
            sdp = Sdp.Register(ServiceId, "Player Remote", local.Port);
            Hub.SetBluetoothStatus("Bluetooth: ready (channel " + local.Port + ")");

            while (running)
            {
                client = listener.Accept();
                using (var phone = new PhoneLink(Sdp.DeviceName(((BthEndPoint)client.RemoteEndPoint).Address), "Bluetooth"))
                {
                    try
                    {
                        using (var reader = new StreamReader(new NetworkStream(client, true), Encoding.UTF8))
                        {
                            string line;
                            while ((line = reader.ReadLine()) != null)
                                if (!phone.Handle(line)) Hub.Execute(line);
                        }
                    }
                    catch (IOException) { /* phone went away */ }
                }
                client = null;
            }
        }

        void Cleanup()
        {
            try { if (client != null) client.Close(); } catch { }
            try { if (listener != null) listener.Close(); } catch { }
            if (sdp != null) sdp.Dispose();
            client = null; listener = null; sdp = null;
        }

        public void Stop()
        {
            running = false;
            Cleanup();
        }
    }

    /// <summary>SOCKADDR_BTH, so the managed Socket class can bind/accept Bluetooth sockets.</summary>
    class BthEndPoint : EndPoint
    {
        public const int AF_BTH = 32, BTHPROTO_RFCOMM = 3, BT_PORT_ANY = -1, Size = 30;
        public const int SOL_RFCOMM = 3, SO_BTH_AUTHENTICATE = unchecked((int)0x80000001);

        public readonly ulong Address;
        public readonly Guid Service;
        public readonly int Port;

        public BthEndPoint(ulong address, Guid service, int port)
        {
            Address = address; Service = service; Port = port;
        }

        public override AddressFamily AddressFamily { get { return (AddressFamily)AF_BTH; } }

        public byte[] ToBytes()
        {
            var b = new byte[Size];
            BitConverter.GetBytes((ushort)AF_BTH).CopyTo(b, 0);
            BitConverter.GetBytes(Address).CopyTo(b, 2);
            Service.ToByteArray().CopyTo(b, 10);
            BitConverter.GetBytes(Port).CopyTo(b, 26);
            return b;
        }

        public override SocketAddress Serialize()
        {
            var sa = new SocketAddress(AddressFamily, Size);
            byte[] b = ToBytes();
            for (int i = 2; i < Size; i++) sa[i] = b[i];
            return sa;
        }

        public override EndPoint Create(SocketAddress sa)
        {
            var b = new byte[Size];
            for (int i = 0; i < Size && i < sa.Size; i++) b[i] = sa[i];
            var g = new byte[16];
            Array.Copy(b, 10, g, 0, 16);
            return new BthEndPoint(BitConverter.ToUInt64(b, 2), new Guid(g), BitConverter.ToInt32(b, 26));
        }
    }

    /// <summary>Win32 calls for SDP service registration and device names.</summary>
    static class Sdp
    {
        const int NS_BTH = 16, RNRSERVICE_REGISTER = 0, RNRSERVICE_DELETE = 2;

        [StructLayout(LayoutKind.Sequential)]
        struct SYSTEMTIME { public ushort y, mo, dow, d, h, mi, s, ms; }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        struct BLUETOOTH_DEVICE_INFO
        {
            public int dwSize;
            public ulong Address;
            public uint ulClassofDevice;
            public int fConnected, fRemembered, fAuthenticated;
            public SYSTEMTIME stLastSeen, stLastUsed;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 248)] public string szName;
        }

        // WSAQUERYSETW is 15 fields; we only need dwSize, dwNameSpace and lpBlob.
        static readonly int QsSize = IntPtr.Size == 8 ? 120 : 60;
        static readonly int QsNameSpace = IntPtr.Size == 8 ? 40 : 20;
        static readonly int QsBlob = IntPtr.Size == 8 ? 112 : 56;

        [DllImport("ws2_32.dll", SetLastError = true)]
        static extern int WSASetServiceW(IntPtr qs, int op, int flags);

        [DllImport("bthprops.cpl", SetLastError = true)]
        static extern int BluetoothGetDeviceInfo(IntPtr hRadio, ref BLUETOOTH_DEVICE_INFO info);

        public sealed class Registration : IDisposable
        {
            internal IntPtr querySet;
            internal IntPtr[] memory;

            public void Dispose()
            {
                if (memory == null) return;
                WSASetServiceW(querySet, RNRSERVICE_DELETE, 0);
                foreach (var m in memory) Marshal.FreeHGlobal(m);
                memory = null;
            }
        }

        /// <summary>
        /// Publishes a raw SDP record (service UUID + RFCOMM channel) through BTH_SET_SERVICE.
        /// The simpler CSADDR_INFO form of WSASetService fails with WSAEINVAL on some PCs.
        /// </summary>
        public static Registration Register(Guid service, string name, int channel)
        {
            byte[] record = Seq(
                AttrId(0x0001), Seq(Uuid128(service)),                                   // ServiceClassIDList
                AttrId(0x0004), Seq(Seq(Uuid16(0x0100)),                                  // L2CAP
                                    Seq(Uuid16(0x0003), new byte[] { 0x08, (byte)channel })), // RFCOMM + channel
                AttrId(0x0005), Seq(Uuid16(0x1002)),                                      // PublicBrowseRoot
                AttrId(0x0100), Text(name));                                              // ServiceName

            // BTH_SET_SERVICE: pSdpVersion, pRecordHandle, fCodService, Reserved[5], ulRecordLength, pRecord[]
            int header = 2 * IntPtr.Size + 4 + 5 * 4 + 4;
            IntPtr version = Alloc(4);
            Marshal.WriteInt32(version, 1); // BTH_SDP_VERSION
            IntPtr handle = Alloc(8);
            IntPtr set = Alloc(header + record.Length);
            Marshal.WriteIntPtr(set, 0, version);
            Marshal.WriteIntPtr(set, IntPtr.Size, handle);
            Marshal.WriteInt32(set, header - 4, record.Length);
            Marshal.Copy(record, 0, new IntPtr(set.ToInt64() + header), record.Length);

            IntPtr blob = Alloc(2 * IntPtr.Size); // BLOB { cbSize, pBlobData }
            Marshal.WriteInt32(blob, 0, header + record.Length);
            Marshal.WriteIntPtr(blob, IntPtr.Size, set);

            IntPtr qs = Alloc(QsSize);
            Marshal.WriteInt32(qs, 0, QsSize);
            Marshal.WriteInt32(qs, QsNameSpace, NS_BTH);
            Marshal.WriteIntPtr(qs, QsBlob, blob);

            var reg = new Registration { querySet = qs, memory = new[] { version, handle, set, blob, qs } };
            if (WSASetServiceW(qs, RNRSERVICE_REGISTER, 0) != 0)
            {
                int err = Marshal.GetLastWin32Error();
                foreach (var m in reg.memory) Marshal.FreeHGlobal(m);
                throw new SocketException(err);
            }
            return reg;
        }

        static IntPtr Alloc(int size)
        {
            IntPtr p = Marshal.AllocHGlobal(size);
            for (int i = 0; i < size; i++) Marshal.WriteByte(p, i, 0);
            return p;
        }

        // SDP data elements
        static byte[] Seq(params byte[][] items)
        {
            var body = new List<byte>();
            foreach (var i in items) body.AddRange(i);
            var r = new List<byte> { 0x35, (byte)body.Count };
            r.AddRange(body);
            return r.ToArray();
        }

        static byte[] AttrId(int id) { return new byte[] { 0x09, (byte)(id >> 8), (byte)id }; }
        static byte[] Uuid16(int id) { return new byte[] { 0x19, (byte)(id >> 8), (byte)id }; }

        static byte[] Uuid128(Guid g)
        {
            string hex = g.ToString("N"); // big-endian byte order, as SDP expects
            var r = new byte[17];
            r[0] = 0x1C;
            for (int i = 0; i < 16; i++) r[i + 1] = Convert.ToByte(hex.Substring(i * 2, 2), 16);
            return r;
        }

        static byte[] Text(string s)
        {
            byte[] t = Encoding.UTF8.GetBytes(s);
            var r = new List<byte> { 0x25, (byte)t.Length };
            r.AddRange(t);
            return r.ToArray();
        }

        public static string DeviceName(ulong address)
        {
            try
            {
                var info = new BLUETOOTH_DEVICE_INFO { Address = address };
                info.dwSize = Marshal.SizeOf(typeof(BLUETOOTH_DEVICE_INFO));
                if (BluetoothGetDeviceInfo(IntPtr.Zero, ref info) == 0 && !string.IsNullOrEmpty(info.szName))
                    return info.szName;
            }
            catch { }
            return address.ToString("X12");
        }
    }

    /// <summary>Turns HID usage codes into Windows key presses.</summary>
    static class Keys
    {
        [DllImport("user32.dll")]
        static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);

        [DllImport("user32.dll")]
        static extern uint MapVirtualKey(uint code, uint mapType);

        const uint EXTENDED = 0x1, KEYUP = 0x2;
        const byte VK_SHIFT = 0x10, VK_CONTROL = 0x11, VK_MENU = 0x12;

        public static void Press(int mods, int usage)
        {
            byte vk = KeyboardVk(usage);
            if (vk == 0) return;
            if ((mods & 0x01) != 0) Send(VK_CONTROL, false);
            if ((mods & 0x02) != 0) Send(VK_SHIFT, false);
            if ((mods & 0x04) != 0) Send(VK_MENU, false);
            Send(vk, false);
            Send(vk, true);
            if ((mods & 0x04) != 0) Send(VK_MENU, true);
            if ((mods & 0x02) != 0) Send(VK_SHIFT, true);
            if ((mods & 0x01) != 0) Send(VK_CONTROL, true);
        }

        public static void Media(int usage)
        {
            byte vk;
            switch (usage)
            {
                case 0xCD: vk = 0xB3; break; // play/pause
                case 0xB5: vk = 0xB0; break; // next track
                case 0xB6: vk = 0xB1; break; // previous track
                case 0xB7: vk = 0xB2; break; // stop
                case 0xE2: vk = 0xAD; break; // mute
                case 0xE9: vk = 0xAF; break; // volume up
                case 0xEA: vk = 0xAE; break; // volume down
                default: return;
            }
            Send(vk, false);
            Send(vk, true);
        }

        static byte KeyboardVk(int u)
        {
            if (u >= 0x04 && u <= 0x1D) return (byte)('A' + u - 0x04);
            if (u >= 0x1E && u <= 0x26) return (byte)('1' + u - 0x1E);
            if (u >= 0x3A && u <= 0x45) return (byte)(0x70 + u - 0x3A); // F1-F12
            switch (u)
            {
                case 0x27: return (byte)'0';
                case 0x28: return 0x0D; // Enter
                case 0x29: return 0x1B; // Esc
                case 0x2A: return 0x08; // Backspace
                case 0x2B: return 0x09; // Tab
                case 0x2C: return 0x20; // Space
                case 0x2D: return 0xBD; // -
                case 0x2E: return 0xBB; // =
                case 0x2F: return 0xDB; // [
                case 0x30: return 0xDD; // ]
                case 0x31: return 0xDC; // \
                case 0x33: return 0xBA; // ;
                case 0x34: return 0xDE; // '
                case 0x35: return 0xC0; // `
                case 0x36: return 0xBC; // ,
                case 0x37: return 0xBE; // .
                case 0x38: return 0xBF; // /
                case 0x49: return 0x2D; // Insert
                case 0x4C: return 0x2E; // Delete
                case 0x4A: return 0x24; // Home
                case 0x4B: return 0x21; // Page Up
                case 0x4D: return 0x23; // End
                case 0x4E: return 0x22; // Page Down
                case 0x4F: return 0x27; // Right
                case 0x50: return 0x25; // Left
                case 0x51: return 0x28; // Down
                case 0x52: return 0x26; // Up
                default: return 0;
            }
        }

        static void Send(byte vk, bool up)
        {
            bool extended = (vk >= 0x21 && vk <= 0x28) || vk == 0x2D || vk == 0x2E || (vk >= 0xAD && vk <= 0xB3);
            uint flags = (extended ? EXTENDED : 0) | (up ? KEYUP : 0);
            keybd_event(vk, (byte)MapVirtualKey(vk, 0), flags, UIntPtr.Zero);
        }
    }
}
