using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace HelmLinkLauncher
{
    internal static class Program
    {
        private const string MutexName = "Local\\HelmLinkOnePointLauncher_v1";

        [STAThread]
        private static void Main(string[] args)
        {
            bool createdNew;
            using (var mutex = new Mutex(true, MutexName, out createdNew))
            {
                if (!createdNew)
                {
                    MessageBox.Show(
                        "HelmLink Launcher is already running.\nCheck your taskbar or system tray icon.",
                        "HelmLink",
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Information
                    );
                    return;
                }

                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                bool startHidden = args.Any(a => a.Equals("--hidden", StringComparison.OrdinalIgnoreCase));
                Application.Run(new LauncherForm(startHidden));
            }
        }
    }

    internal sealed class LauncherForm : Form
    {
        private static readonly HttpClient _http = new HttpClient { Timeout = TimeSpan.FromSeconds(5) };

        private readonly string _baseDir;
        private readonly string _dataDir;
        private readonly string _serverDir;
        private readonly string _webDir;
        private readonly string _desktopExe;
        private readonly string _nodeExe;
        private readonly int _port = 8080;
        private readonly bool _startHidden;

        private Process _serverProc;
        private Process _desktopProc;
        private BluetoothBridge _btBridge;
        private bool _exiting;
        private bool _logsVisible;

        private Label _statusDot;
        private Label _statusLabel;
        private Label _subStatusLabel;
        private TextBox _localUrlBox;
        private TextBox _lanUrlBox;
        private TextBox _tsUrlBox;
        private Button _openDesktopBtn;
        private Button _openWebBtn;
        private Button _restartBtn;
        private Button _toggleLogsBtn;
        private Button _exitBtn;
        private TextBox _logBox;
        private NotifyIcon _trayIcon;

        public LauncherForm(bool startHidden)
        {
            _startHidden = startHidden;
            _baseDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\');
            _dataDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "HelmLink"
            );
            Directory.CreateDirectory(Path.Combine(_dataDir, "data"));

            _serverDir = Path.Combine(_baseDir, "server");
            _webDir = Path.Combine(_baseDir, "web");
            _desktopExe = ResolveDesktopExe();
            _nodeExe = ResolveNodeExe();

            BuildUi();
            BuildTray();

            Load += async (s, e) =>
            {
                if (_startHidden)
                {
                    WindowState = FormWindowState.Minimized;
                    ShowInTaskbar = false;
                    Hide();
                }
                await StartAllAsync(launchDesktop: true);
                StartBluetoothBridge();
            };

            FormClosing += (s, e) =>
            {
                if (!_exiting && e.CloseReason == CloseReason.UserClosing)
                {
                    e.Cancel = true;
                    Hide();
                    ShowInTaskbar = false;
                    _trayIcon.ShowBalloonTip(
                        2500,
                        "HelmLink is still running",
                        "Your server, discovery, and remote host stay active in the system tray.",
                        ToolTipIcon.Info
                    );
                }
                else
                {
                    CleanupProcesses();
                }
            };
        }

        private string ResolveDesktopExe()
        {
            string[] candidates =
            {
                Path.Combine(_baseDir, "desktop-app", "HelmLink.exe"),
                Path.Combine(_baseDir, "desktop", "dist", "win-unpacked", "HelmLink.exe"),
                Path.Combine(_baseDir, "HelmLinkDesktop.exe")
            };
            foreach (var c in candidates)
            {
                if (File.Exists(c)) return c;
            }
            return null;
        }

        private string ResolveNodeExe()
        {
            string bundled = Path.Combine(_baseDir, "runtime", "node.exe");
            if (File.Exists(bundled)) return bundled;
            string progFiles = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "nodejs", "node.exe");
            if (File.Exists(progFiles)) return progFiles;
            return "node.exe";
        }

        private void BuildUi()
        {
            Text = "HelmLink v2.1.0 — One-Point Launcher";
            Size = new Size(560, 450);
            FormBorderStyle = FormBorderStyle.FixedSingle;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(11, 17, 24);
            ForeColor = Color.FromArgb(238, 244, 250);
            Font = new Font("Segoe UI", 9.5f);

            try
            {
                string ico = Path.Combine(_baseDir, "icon.ico");
                if (File.Exists(ico)) Icon = new Icon(ico);
                else Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch { }

            var header = new Panel
            {
                Dock = DockStyle.Top,
                Height = 76,
                BackColor = Color.FromArgb(18, 27, 38),
                Padding = new Padding(20, 14, 20, 12)
            };
            var title = new Label
            {
                Text = "HelmLink Control Center v2.1",
                Font = new Font("Segoe UI", 14.5f, FontStyle.Bold),
                ForeColor = Color.FromArgb(56, 189, 248),
                AutoSize = true,
                Location = new Point(20, 12)
            };
            var subtitle = new Label
            {
                Text = "720p60 Smooth E2EE • Wi-Fi Auto-Discovery • Tailscale Remote • Bluetooth SPP",
                Font = new Font("Segoe UI", 8.4f),
                ForeColor = Color.FromArgb(143, 163, 184),
                AutoSize = true,
                Location = new Point(21, 42)
            };
            header.Controls.Add(title);
            header.Controls.Add(subtitle);

            var statusCard = new Panel
            {
                Location = new Point(20, 92),
                Size = new Size(504, 62),
                BackColor = Color.FromArgb(18, 27, 38)
            };
            _statusDot = new Label
            {
                Text = "●",
                Font = new Font("Segoe UI", 14f, FontStyle.Bold),
                ForeColor = Color.FromArgb(251, 191, 36),
                Location = new Point(14, 15),
                AutoSize = true
            };
            _statusLabel = new Label
            {
                Text = "Starting HelmLink server...",
                Font = new Font("Segoe UI", 10.5f, FontStyle.Bold),
                ForeColor = Color.FromArgb(238, 244, 250),
                Location = new Point(42, 12),
                AutoSize = true
            };
            _subStatusLabel = new Label
            {
                Text = "Initializing local SQLite store, UDP discovery, and Ed25519 hub",
                Font = new Font("Segoe UI", 8.4f),
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(43, 35),
                AutoSize = true
            };
            statusCard.Controls.Add(_statusDot);
            statusCard.Controls.Add(_statusLabel);
            statusCard.Controls.Add(_subStatusLabel);

            var urlCard = new Panel
            {
                Location = new Point(20, 166),
                Size = new Size(504, 138),
                BackColor = Color.FromArgb(18, 27, 38)
            };

            var lblLocal = new Label
            {
                Text = "This PC (Web UI):",
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(14, 16),
                AutoSize = true
            };
            _localUrlBox = new TextBox
            {
                Text = "http://localhost:" + _port,
                ReadOnly = true,
                BorderStyle = BorderStyle.FixedSingle,
                BackColor = Color.FromArgb(11, 17, 24),
                ForeColor = Color.FromArgb(238, 244, 250),
                Location = new Point(145, 13),
                Width = 258
            };
            var copyLocalBtn = MakeButton("Copy", new Point(412, 11), new Size(76, 27), false);
            copyLocalBtn.Click += (s, e) => CopyToClipboard(_localUrlBox.Text);

            string lanIp = GetLanIp();
            string lanUrl = lanIp != null ? "http://" + lanIp + ":" + _port : "Not connected to LAN";
            var lblLan = new Label
            {
                Text = "Home Wi-Fi:",
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(14, 56),
                AutoSize = true
            };
            _lanUrlBox = new TextBox
            {
                Text = lanUrl,
                ReadOnly = true,
                BorderStyle = BorderStyle.FixedSingle,
                BackColor = Color.FromArgb(11, 17, 24),
                ForeColor = Color.FromArgb(56, 189, 248),
                Location = new Point(145, 53),
                Width = 192
            };
            var copyLanBtn = MakeButton("Copy", new Point(344, 51), new Size(64, 27), false);
            copyLanBtn.Click += (s, e) => CopyToClipboard(_lanUrlBox.Text);
            var qrBtn = MakeButton("QR", new Point(414, 51), new Size(74, 27), true);
            qrBtn.Click += async (s, e) => { RefreshLanUrl(); await ShowQrDialogAsync(_lanUrlBox.Text); };

            string tsIp = GetTailscaleIp();
            string tsUrl = tsIp != null ? "http://" + tsIp + ":" + _port : "Install Tailscale for university/4G";
            var lblTs = new Label
            {
                Text = "Remote (Tailscale):",
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(14, 96),
                AutoSize = true
            };
            _tsUrlBox = new TextBox
            {
                Text = tsUrl,
                ReadOnly = true,
                BorderStyle = BorderStyle.FixedSingle,
                BackColor = Color.FromArgb(11, 17, 24),
                ForeColor = tsIp != null ? Color.FromArgb(52, 211, 153) : Color.FromArgb(143, 163, 184),
                Location = new Point(145, 93),
                Width = 192
            };
            var copyTsBtn = MakeButton("Copy", new Point(344, 91), new Size(64, 27), false);
            copyTsBtn.Click += (s, e) => { RefreshLanUrl(); if (_tsUrlBox.Text.StartsWith("http")) CopyToClipboard(_tsUrlBox.Text); };
            var qrTsBtn = MakeButton("QR", new Point(414, 91), new Size(74, 27), false);
            qrTsBtn.Click += async (s, e) =>
            {
                RefreshLanUrl();
                if (!_tsUrlBox.Text.StartsWith("http"))
                {
                    MessageBox.Show("Install & sign into Tailscale on both your PC and phone to get a zero-lag university/4G address (100.x.y.z).", "Tailscale Remote Access", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    return;
                }
                await ShowQrDialogAsync(_tsUrlBox.Text);
            };

            urlCard.Controls.AddRange(new Control[]
            {
                lblLocal, _localUrlBox, copyLocalBtn,
                lblLan, _lanUrlBox, copyLanBtn, qrBtn,
                lblTs, _tsUrlBox, copyTsBtn, qrTsBtn
            });

            _openDesktopBtn = MakeButton("Open Desktop App", new Point(20, 320), new Size(162, 38), true);
            _openDesktopBtn.Click += (s, e) => LaunchDesktopApp();

            _openWebBtn = MakeButton("Open Web / PWA", new Point(192, 320), new Size(156, 38), false);
            _openWebBtn.Click += (s, e) => OpenUrl("http://localhost:" + _port);

            _restartBtn = MakeButton("Restart Server", new Point(358, 320), new Size(166, 38), false);
            _restartBtn.Click += async (s, e) =>
            {
                RefreshLanUrl();
                StopServer();
                await StartAllAsync(launchDesktop: false);
            };

            _toggleLogsBtn = MakeButton("Show Server Logs", new Point(20, 368), new Size(150, 30), false);
            _toggleLogsBtn.Click += (s, e) => ToggleLogs();

            _exitBtn = MakeButton("Stop Server & Quit", new Point(358, 368), new Size(166, 30), false);
            _exitBtn.ForeColor = Color.FromArgb(254, 202, 202);
            _exitBtn.BackColor = Color.FromArgb(59, 23, 27);
            _exitBtn.FlatAppearance.BorderColor = Color.FromArgb(127, 29, 29);
            _exitBtn.Click += (s, e) =>
            {
                _exiting = true;
                Close();
            };

            _logBox = new TextBox
            {
                Location = new Point(20, 412),
                Size = new Size(504, 150),
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(7, 11, 16),
                ForeColor = Color.FromArgb(165, 243, 252),
                Font = new Font("Consolas", 8.5f),
                BorderStyle = BorderStyle.FixedSingle,
                Visible = false
            };

            Controls.AddRange(new Control[]
            {
                header, statusCard, urlCard,
                _openDesktopBtn, _openWebBtn, _restartBtn,
                _toggleLogsBtn, _exitBtn, _logBox
            });
        }

        private Button MakeButton(string text, Point loc, Size sz, bool primary)
        {
            var b = new Button
            {
                Text = text,
                Location = loc,
                Size = sz,
                FlatStyle = FlatStyle.Flat,
                Cursor = Cursors.Hand,
                BackColor = primary ? Color.FromArgb(56, 189, 248) : Color.FromArgb(25, 37, 52),
                ForeColor = primary ? Color.FromArgb(4, 19, 29) : Color.FromArgb(238, 244, 250),
                Font = new Font("Segoe UI", 9.3f, primary ? FontStyle.Bold : FontStyle.Regular)
            };
            b.FlatAppearance.BorderColor = primary ? Color.FromArgb(56, 189, 248) : Color.FromArgb(43, 63, 87);
            b.FlatAppearance.BorderSize = 1;
            return b;
        }

        private void BuildTray()
        {
            var menu = new ContextMenuStrip();
            menu.Items.Add("Open HelmLink Launcher", null, (s, e) => RestoreFromTray());
            menu.Items.Add("Open Desktop App", null, (s, e) => LaunchDesktopApp());
            menu.Items.Add("Open Web UI", null, (s, e) => OpenUrl("http://localhost:" + _port));
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Stop Server & Quit", null, (s, e) =>
            {
                _exiting = true;
                Close();
            });

            _trayIcon = new NotifyIcon
            {
                Text = "HelmLink v2.0 — Running",
                Icon = Icon ?? SystemIcons.Application,
                Visible = true,
                ContextMenuStrip = menu
            };
            _trayIcon.DoubleClick += (s, e) => RestoreFromTray();
        }

        private void RestoreFromTray()
        {
            Show();
            ShowInTaskbar = true;
            WindowState = FormWindowState.Normal;
            Activate();
        }

        private void ToggleLogs()
        {
            _logsVisible = !_logsVisible;
            _logBox.Visible = _logsVisible;
            _toggleLogsBtn.Text = _logsVisible ? "Hide Server Logs" : "Show Server Logs";
            Size = _logsVisible ? new Size(560, 615) : new Size(560, 450);
        }

        private void AppendLog(string line)
        {
            if (IsDisposed) return;
            if (InvokeRequired)
            {
                BeginInvoke((Action)(() => AppendLog(line)));
                return;
            }
            if (_logBox.TextLength > 40000)
            {
                _logBox.Text = _logBox.Text.Substring(_logBox.TextLength - 25000);
            }
            _logBox.AppendText(line + Environment.NewLine);
        }

        private void RefreshLanUrl()
        {
            string lanIp = GetLanIp();
            _lanUrlBox.Text = lanIp != null ? "http://" + lanIp + ":" + _port : "Not connected to LAN";
            string tsIp = GetTailscaleIp();
            if (_tsUrlBox != null)
            {
                _tsUrlBox.Text = tsIp != null ? "http://" + tsIp + ":" + _port : "Install Tailscale for university/4G";
                _tsUrlBox.ForeColor = tsIp != null ? Color.FromArgb(52, 211, 153) : Color.FromArgb(143, 163, 184);
            }
        }

        private void SetStatus(Color dot, string title, string sub)
        {
            if (IsDisposed) return;
            if (InvokeRequired)
            {
                BeginInvoke((Action)(() => SetStatus(dot, title, sub)));
                return;
            }
            _statusDot.ForeColor = dot;
            _statusLabel.Text = title;
            _subStatusLabel.Text = sub;
        }

        private Dictionary<string, string> LoadOrCreateSecrets()
        {
            string secretsFile = Path.Combine(_dataDir, "server-secrets.env");
            var dict = new Dictionary<string, string>();
            if (File.Exists(secretsFile))
            {
                foreach (var raw in File.ReadAllLines(secretsFile))
                {
                    int idx = raw.IndexOf('=');
                    if (idx > 0) dict[raw.Substring(0, idx).Trim()] = raw.Substring(idx + 1).Trim();
                }
            }
            bool dirty = false;
            if (!dict.ContainsKey("JWT_SECRET") || dict["JWT_SECRET"].Length < 32)
            {
                dict["JWT_SECRET"] = RandomHex(32);
                dirty = true;
            }
            if (!dict.ContainsKey("DATA_KEY") || dict["DATA_KEY"].Length < 32)
            {
                dict["DATA_KEY"] = RandomHex(32);
                dirty = true;
            }
            if (dirty)
            {
                File.WriteAllLines(secretsFile, dict.Select(kv => kv.Key + "=" + kv.Value));
            }
            return dict;
        }

        private static string RandomHex(int byteCount)
        {
            var buf = new byte[byteCount];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(buf);
            var sb = new StringBuilder(byteCount * 2);
            foreach (var b in buf) sb.Append(b.ToString("x2"));
            return sb.ToString();
        }

        private void StartBluetoothBridge()
        {
            try
            {
                _btBridge = new BluetoothBridge(_port, AppendLog, () => GetLanIp(), () => GetTailscaleIp(), () => GetMacAddresses(), _http);
                bool ok = _btBridge.Start();
                if (ok) AppendLog("[bluetooth] SPP companion active (discovery + fallback control)");
            }
            catch (Exception ex)
            {
                AppendLog("[bluetooth] Adapter unavailable — Wi-Fi mode active (" + ex.Message + ")");
            }
        }

        private async Task StartAllAsync(bool launchDesktop)
        {
            SetStatus(Color.FromArgb(251, 191, 36), "Starting HelmLink server...", "Checking port " + _port + " and initializing database");
            if (await IsHealthyAsync())
            {
                SetStatus(Color.FromArgb(52, 211, 153), "HelmLink is online", "Server active on port " + _port + " (auto-discovery + Wi-Fi LAN)");
                AppendLog("[launcher] Detected running HelmLink server on port " + _port);
                if (launchDesktop) LaunchDesktopApp();
                return;
            }

            string entry = Path.Combine(_serverDir, "src", "index.js");
            if (!File.Exists(entry))
            {
                SetStatus(Color.FromArgb(248, 113, 113), "Server files missing", "Expected: " + entry);
                AppendLog("[error] Missing server entrypoint: " + entry);
                return;
            }

            var secrets = LoadOrCreateSecrets();
            var psi = new ProcessStartInfo
            {
                FileName = _nodeExe,
                Arguments = "--no-warnings \"" + entry + "\"",
                WorkingDirectory = _serverDir,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true
            };
            psi.EnvironmentVariables["NODE_ENV"] = "production";
            psi.EnvironmentVariables["PORT"] = _port.ToString();
            psi.EnvironmentVariables["HOST"] = "0.0.0.0";
            psi.EnvironmentVariables["DISCOVERY_PORT"] = "48080";
            psi.EnvironmentVariables["DB_PATH"] = Path.Combine(_dataDir, "data", "helmlink.db");
            psi.EnvironmentVariables["WEB_DIR"] = _webDir;
            psi.EnvironmentVariables["JWT_SECRET"] = secrets["JWT_SECRET"];
            psi.EnvironmentVariables["DATA_KEY"] = secrets["DATA_KEY"];

            try
            {
                _serverProc = new Process { StartInfo = psi, EnableRaisingEvents = true };
                _serverProc.OutputDataReceived += (s, e) => { if (e.Data != null) AppendLog("[server] " + e.Data); };
                _serverProc.ErrorDataReceived += (s, e) => { if (e.Data != null) AppendLog("[stderr] " + e.Data); };
                _serverProc.Exited += (s, e) =>
                {
                    if (!_exiting)
                        SetStatus(Color.FromArgb(248, 113, 113), "Server stopped", "Click Restart Server to bring it back online");
                };
                _serverProc.Start();
                _serverProc.BeginOutputReadLine();
                _serverProc.BeginErrorReadLine();
                AppendLog("[launcher] Started Node server (PID " + _serverProc.Id + ")");
            }
            catch (Exception ex)
            {
                SetStatus(Color.FromArgb(248, 113, 113), "Could not start server", ex.Message);
                AppendLog("[error] " + ex.Message);
                return;
            }

            bool healthy = false;
            for (int i = 0; i < 30; i++)
            {
                await Task.Delay(300);
                if (await IsHealthyAsync())
                {
                    healthy = true;
                    break;
                }
            }

            if (healthy)
            {
                SetStatus(Color.FromArgb(52, 211, 153), "HelmLink is online", "TCP " + _port + " • UDP 48080 auto-discovery • Bluetooth companion");
                if (launchDesktop) LaunchDesktopApp();
            }
            else
            {
                SetStatus(Color.FromArgb(248, 113, 113), "Server health check timed out", "Open Server Logs to inspect details");
            }
        }

        private async Task<bool> IsHealthyAsync()
        {
            try
            {
                using (var cts = new CancellationTokenSource(900))
                {
                    var res = await _http.GetAsync("http://127.0.0.1:" + _port + "/healthz", cts.Token);
                    return res.IsSuccessStatusCode;
                }
            }
            catch
            {
                return false;
            }
        }

        private void LaunchDesktopApp()
        {
            try
            {
                if (_desktopExe != null && File.Exists(_desktopExe))
                {
                    var psi = new ProcessStartInfo
                    {
                        FileName = _desktopExe,
                        WorkingDirectory = Path.GetDirectoryName(_desktopExe),
                        UseShellExecute = false
                    };
                    psi.EnvironmentVariables["HELMLINK_SERVER"] = "http://127.0.0.1:" + _port;
                    _desktopProc = Process.Start(psi);
                    AppendLog("[launcher] Launched Desktop app: " + _desktopExe);
                }
                else
                {
                    OpenUrl("http://localhost:" + _port);
                    AppendLog("[launcher] Opened Web UI in default browser");
                }
            }
            catch (Exception ex)
            {
                AppendLog("[error] Failed to launch desktop app: " + ex.Message);
                MessageBox.Show("Could not launch HelmLink Desktop:\n" + ex.Message, "HelmLink", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        private void OpenUrl(string url)
        {
            try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); } catch { }
        }

        private void CopyToClipboard(string text)
        {
            try
            {
                Clipboard.SetText(text);
                _subStatusLabel.Text = "Copied to clipboard: " + text;
            }
            catch { }
        }

        private async Task ShowQrDialogAsync(string targetUrl)
        {
            if (string.IsNullOrWhiteSpace(targetUrl) || !targetUrl.StartsWith("http"))
            {
                MessageBox.Show("Connect your PC to Wi-Fi/LAN or Tailscale first so a phone URL is available.", "HelmLink QR", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            try
            {
                byte[] png = await _http.GetByteArrayAsync("http://127.0.0.1:" + _port + "/api/qr?url=" + Uri.EscapeDataString(targetUrl));
                using (var ms = new MemoryStream(png))
                using (var img = Image.FromStream(ms))
                using (var dlg = new Form
                {
                    Text = "Scan with HelmLink Android App",
                    Size = new Size(340, 390),
                    FormBorderStyle = FormBorderStyle.FixedDialog,
                    MaximizeBox = false,
                    MinimizeBox = false,
                    StartPosition = FormStartPosition.CenterParent,
                    BackColor = Color.FromArgb(11, 17, 24),
                    ForeColor = Color.FromArgb(238, 244, 250)
                })
                {
                    var pic = new PictureBox
                    {
                        Image = (Image)img.Clone(),
                        SizeMode = PictureBoxSizeMode.Zoom,
                        Location = new Point(32, 18),
                        Size = new Size(260, 260),
                        BackColor = Color.White
                    };
                    var lbl = new Label
                    {
                        Text = targetUrl + "\nOpen HelmLink on Android -> Scan QR",
                        Location = new Point(16, 288),
                        Size = new Size(292, 46),
                        TextAlign = ContentAlignment.MiddleCenter,
                        ForeColor = Color.FromArgb(143, 163, 184),
                        Font = new Font("Segoe UI", 8.8f)
                    };
                    dlg.Controls.Add(pic);
                    dlg.Controls.Add(lbl);
                    dlg.ShowDialog(this);
                }
            }
            catch (Exception ex)
            {
                MessageBox.Show("Could not generate QR code. Make sure the server is online.\n\n" + ex.Message, "HelmLink QR", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        private static string GetLanIp()
        {
            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    if (ni.Description.IndexOf("Virtual", StringComparison.OrdinalIgnoreCase) >= 0 ||
                        ni.Description.IndexOf("Hyper-V", StringComparison.OrdinalIgnoreCase) >= 0 ||
                        ni.Description.IndexOf("Tailscale", StringComparison.OrdinalIgnoreCase) >= 0) continue;
                    foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ua.Address))
                        {
                            byte[] b = ua.Address.GetAddressBytes();
                            if (b.Length == 4 && b[0] == 100 && b[1] >= 64 && b[1] <= 127) continue;
                            return ua.Address.ToString();
                        }
                    }
                }
            }
            catch { }
            return null;
        }

        private static string GetTailscaleIp()
        {
            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    bool isTs = ni.Name.IndexOf("Tailscale", StringComparison.OrdinalIgnoreCase) >= 0 ||
                                ni.Description.IndexOf("Tailscale", StringComparison.OrdinalIgnoreCase) >= 0;
                    foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ua.Address))
                        {
                            byte[] b = ua.Address.GetAddressBytes();
                            bool isCgnat = b.Length == 4 && b[0] == 100 && b[1] >= 64 && b[1] <= 127;
                            if (isTs || isCgnat) return ua.Address.ToString();
                        }
                    }
                }
            }
            catch { }
            return null;
        }

        private static string[] GetMacAddresses()
        {
            var list = new List<string>();
            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    byte[] bytes = ni.GetPhysicalAddress().GetAddressBytes();
                    if (bytes == null || bytes.Length != 6) continue;
                    if (bytes.All(b => b == 0)) continue;
                    string mac = string.Join(":", bytes.Select(b => b.ToString("x2")));
                    if (!list.Contains(mac)) list.Add(mac);
                }
            }
            catch { }
            return list.ToArray();
        }

        private void StopServer()
        {
            try
            {
                if (_serverProc != null && !_serverProc.HasExited)
                {
                    _serverProc.Kill();
                    _serverProc.WaitForExit(2000);
                }
            }
            catch { }
            _serverProc = null;
        }

        private void CleanupProcesses()
        {
            try { if (_btBridge != null) _btBridge.Stop(); } catch { }
            if (_trayIcon != null) _trayIcon.Visible = false;
            StopServer();
            try
            {
                if (_desktopProc != null && !_desktopProc.HasExited) _desktopProc.CloseMainWindow();
            }
            catch { }
        }
    }

    /// <summary>
    /// Zero-dependency Windows Bluetooth RFCOMM (SPP) companion listener using ws2_32.dll.
    /// Authenticates connecting Android phones against the local HelmLink server API
    /// (requiring a valid trusted Device token), returns the PC's current Wi-Fi URL + MACs,
    /// and accepts low-latency fallback mouse/keyboard/clipboard commands when Wi-Fi is offline.
    /// </summary>
    internal sealed class BluetoothBridge
    {
        // Standard Serial Port Profile (SPP) UUID — advertised reliably across Windows Bluetooth stacks
        private static readonly Guid ServiceGuid = new Guid("00001101-0000-1000-8000-00805f9b34fb");
        private const int AF_BTH = 32;
        private const int SOCK_STREAM = 1;
        private const int BTHPROTO_RFCOMM = 3;
        private const int NS_BTH = 16;
        private const int RNRSERVICE_REGISTER = 0;
        private const int RNRSERVICE_DELETE = 2;
        private const uint BT_PORT_ANY = 0xFFFFFFFF;
        private static readonly IntPtr INVALID_SOCKET = new IntPtr(-1);

        private readonly int _httpPort;
        private readonly Action<string> _log;
        private readonly Func<string> _getLanIp;
        private readonly Func<string> _getTailscaleIp;
        private readonly Func<string[]> _getMacs;
        private readonly HttpClient _http;

        private IntPtr _listenSock = INVALID_SOCKET;
        private volatile bool _running;
        private Thread _acceptThread;
        private WSAQUERYSET _serviceQuery;
        private IntPtr _sockAddrPtr = IntPtr.Zero;
        private IntPtr _csaPtr = IntPtr.Zero;
        private IntPtr _guidPtr = IntPtr.Zero;
        private IntPtr _namePtr = IntPtr.Zero;

        public BluetoothBridge(int httpPort, Action<string> log, Func<string> getLanIp, Func<string> getTailscaleIp, Func<string[]> getMacs, HttpClient http)
        {
            _httpPort = httpPort;
            _log = log;
            _getLanIp = getLanIp;
            _getTailscaleIp = getTailscaleIp;
            _getMacs = getMacs;
            _http = http;
        }

        public bool Start()
        {
            WSADATA wsa;
            if (WSAStartup(0x0202, out wsa) != 0)
            {
                _log("[bluetooth] Winsock initialization failed");
                return false;
            }

            _listenSock = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
            if (_listenSock == INVALID_SOCKET)
            {
                _log("[bluetooth] Adapter unavailable — Wi-Fi mode active");
                return false;
            }

            var addr = new SOCKADDR_BTH
            {
                addressFamily = AF_BTH,
                btAddr = 0,
                serviceClassId = ServiceGuid,
                port = BT_PORT_ANY
            };
            int addrSize = Marshal.SizeOf(typeof(SOCKADDR_BTH));
            _sockAddrPtr = Marshal.AllocHGlobal(addrSize);
            Marshal.StructureToPtr(addr, _sockAddrPtr, false);

            if (bind(_listenSock, _sockAddrPtr, addrSize) != 0)
            {
                _log("[bluetooth] Adapter off or unavailable — Wi-Fi mode active");
                closesocket(_listenSock);
                _listenSock = INVALID_SOCKET;
                FreeServiceBuffers();
                return false;
            }

            int outLen = addrSize;
            getsockname(_listenSock, _sockAddrPtr, ref outLen);

            if (listen(_listenSock, 2) != 0)
            {
                _log("[bluetooth] Could not listen on RFCOMM socket");
                closesocket(_listenSock);
                _listenSock = INVALID_SOCKET;
                FreeServiceBuffers();
                return false;
            }

            RegisterSdpService(addrSize);
            _running = true;
            _acceptThread = new Thread(AcceptLoop) { IsBackground = true, Name = "HelmLink-BT-Accept" };
            _acceptThread.Start();
            return true;
        }

        private void RegisterSdpService(int addrSize)
        {
            try
            {
                _guidPtr = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(Guid)));
                Marshal.StructureToPtr(ServiceGuid, _guidPtr, false);
                _namePtr = Marshal.StringToHGlobalUni("HelmLink Companion");

                var csa = new CSADDR_INFO
                {
                    LocalAddr = new SOCKET_ADDRESS { lpSockaddr = _sockAddrPtr, iSockaddrLength = addrSize },
                    RemoteAddr = new SOCKET_ADDRESS { lpSockaddr = IntPtr.Zero, iSockaddrLength = 0 },
                    iSocketType = SOCK_STREAM,
                    iProtocol = BTHPROTO_RFCOMM
                };
                _csaPtr = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(CSADDR_INFO)));
                Marshal.StructureToPtr(csa, _csaPtr, false);

                _serviceQuery = new WSAQUERYSET
                {
                    dwSize = Marshal.SizeOf(typeof(WSAQUERYSET)),
                    lpszServiceInstanceName = _namePtr,
                    lpServiceClassId = _guidPtr,
                    dwNameSpace = NS_BTH,
                    dwNumberOfCsAddrs = 1,
                    lpcsaBuffer = _csaPtr
                };
                int rc = WSASetService(ref _serviceQuery, RNRSERVICE_REGISTER, 0);
                if (rc != 0) _log("[bluetooth] SDP registration returned " + WSAGetLastError());
            }
            catch (Exception ex)
            {
                _log("[bluetooth] SDP warning: " + ex.Message);
            }
        }

        private void AcceptLoop()
        {
            while (_running && _listenSock != INVALID_SOCKET)
            {
                IntPtr client = accept(_listenSock, IntPtr.Zero, IntPtr.Zero);
                if (client == INVALID_SOCKET)
                {
                    if (!_running) break;
                    Thread.Sleep(250);
                    continue;
                }
                ThreadPool.QueueUserWorkItem(_ => HandleClient(client));
            }
        }

        private void HandleClient(IntPtr sock)
        {
            try
            {
                int timeoutMs = 10000;
                setsockopt(sock, 0xFFFF, 0x1006, ref timeoutMs, sizeof(int)); // SO_RCVTIMEO

                string authLine = ReadLine(sock);
                if (string.IsNullOrEmpty(authLine)) return;
                string type = JsonStr(authLine, "t");
                string token = JsonStr(authLine, "token");
                if (type != "bt_auth" || !VerifyTrustedDeviceToken(token))
                {
                    SendLine(sock, "{\"t\":\"bt_error\",\"e\":\"unauthorized\"}");
                    _log("[bluetooth] Rejected unverified connection");
                    return;
                }

                // Clear receive timeout for idle control sessions
                int noTimeout = 0;
                setsockopt(sock, 0xFFFF, 0x1006, ref noTimeout, sizeof(int));

                string lanIp = _getLanIp();
                string url = lanIp != null ? "http://" + lanIp + ":" + _httpPort : "";
                string tsIp = _getTailscaleIp();
                string tsUrl = tsIp != null ? "http://" + tsIp + ":" + _httpPort : "";
                string macsJson = "[" + string.Join(",", _getMacs().Select(m => "\"" + EscapeJson(m) + "\"")) + "]";
                SendLine(sock,
                    "{\"t\":\"bt_hello\",\"name\":\"" + EscapeJson(Environment.MachineName) +
                    "\",\"url\":\"" + EscapeJson(url) +
                    "\",\"tailscaleUrl\":\"" + EscapeJson(tsUrl) +
                    "\",\"macs\":" + macsJson + "}");
                _log("[bluetooth] Verified device connected");

                while (_running)
                {
                    string line = ReadLine(sock);
                    if (line == null) break;
                    if (line.Length == 0) continue;
                    DispatchCommand(sock, line);
                }
            }
            catch (Exception ex)
            {
                _log("[bluetooth] Session ended: " + ex.Message);
            }
            finally
            {
                try { closesocket(sock); } catch { }
            }
        }

        private bool VerifyTrustedDeviceToken(string token)
        {
            if (string.IsNullOrWhiteSpace(token) || token.Length < 16) return false;
            try
            {
                var req = new HttpRequestMessage(HttpMethod.Get, "http://127.0.0.1:" + _httpPort + "/api/devices");
                req.Headers.Add("Authorization", "Device " + token);
                var resp = _http.SendAsync(req).GetAwaiter().GetResult();
                return resp.IsSuccessStatusCode;
            }
            catch
            {
                return false;
            }
        }

        private void DispatchCommand(IntPtr sock, string json)
        {
            string t = JsonStr(json, "t");
            switch (t)
            {
                case "mm":
                    {
                        double dx = JsonNum(json, "dx", double.NaN);
                        double dy = JsonNum(json, "dy", double.NaN);
                        if (!double.IsNaN(dx) && !double.IsNaN(dy))
                        {
                            POINT pt;
                            if (GetCursorPos(out pt))
                                SetCursorPos(pt.X + (int)Math.Round(dx), pt.Y + (int)Math.Round(dy));
                        }
                        else
                        {
                            double x = JsonNum(json, "x", double.NaN);
                            double y = JsonNum(json, "y", double.NaN);
                            if (!double.IsNaN(x) && !double.IsNaN(y))
                            {
                                var b = Screen.PrimaryScreen.Bounds;
                                SetCursorPos(
                                    b.Left + (int)Math.Round(Math.Max(0, Math.Min(1, x)) * (b.Width - 1)),
                                    b.Top + (int)Math.Round(Math.Max(0, Math.Min(1, y)) * (b.Height - 1))
                                );
                            }
                        }
                        break;
                    }
                case "md":
                case "mu":
                    {
                        int btn = (int)JsonNum(json, "b", 0);
                        uint flag = t == "md"
                            ? (btn == 2 ? 0x0008u : btn == 1 ? 0x0020u : 0x0002u)
                            : (btn == 2 ? 0x0010u : btn == 1 ? 0x0040u : 0x0004u);
                        mouse_event(flag, 0, 0, 0, UIntPtr.Zero);
                        break;
                    }
                case "wh":
                    {
                        int dy = (int)JsonNum(json, "dy", 0);
                        if (dy != 0) mouse_event(0x0800u, 0, 0, unchecked((uint)(-dy * 2)), UIntPtr.Zero);
                        break;
                    }
                case "key":
                    {
                        string code = JsonStr(json, "code");
                        if (code == "Enter") SendKeysSta("{ENTER}");
                        else if (code == "Backspace") SendKeysSta("{BACKSPACE}");
                        else if (code == "Escape") SendKeysSta("{ESC}");
                        break;
                    }
                case "text":
                    {
                        string s = JsonStr(json, "s");
                        if (!string.IsNullOrEmpty(s))
                        {
                            string safe = Regex.Replace(s.Substring(0, Math.Min(s.Length, 1000)), @"[+^%~()\[\]{}]", "{$0}");
                            SendKeysSta(safe);
                        }
                        break;
                    }
                case "clip.set":
                    {
                        string text = JsonStr(json, "text");
                        RunOnSta(() => { try { Clipboard.SetText(text ?? ""); } catch { } });
                        break;
                    }
                case "clip.get":
                    {
                        string text = "";
                        RunOnSta(() => { try { if (Clipboard.ContainsText()) text = Clipboard.GetText(); } catch { } });
                        SendLine(sock, "{\"t\":\"clip\",\"text\":\"" + EscapeJson(text) + "\"}");
                        break;
                    }
            }
        }

        private static void SendKeysSta(string keys)
        {
            RunOnSta(() => { try { SendKeys.SendWait(keys); } catch { } });
        }

        private static void RunOnSta(Action action)
        {
            var t = new Thread(() => action());
            t.SetApartmentState(ApartmentState.STA);
            t.Start();
            t.Join(1500);
        }

        private static string ReadLine(IntPtr sock)
        {
            var sb = new MemoryStream();
            var buf = new byte[1];
            while (sb.Length < 16384)
            {
                int n = recv(sock, buf, 1, 0);
                if (n <= 0) return null;
                if (buf[0] == (byte)'\n') break;
                if (buf[0] != (byte)'\r') sb.WriteByte(buf[0]);
            }
            return Encoding.UTF8.GetString(sb.ToArray());
        }

        private static void SendLine(IntPtr sock, string line)
        {
            byte[] data = Encoding.UTF8.GetBytes(line + "\n");
            send(sock, data, data.Length, 0);
        }

        private static string JsonStr(string json, string key)
        {
            var m = Regex.Match(json, "\"" + Regex.Escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
            if (!m.Success) return "";
            return Regex.Unescape(m.Groups[1].Value);
        }

        private static double JsonNum(string json, string key, double fallback)
        {
            var m = Regex.Match(json, "\"" + Regex.Escape(key) + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
            double v;
            return m.Success && double.TryParse(m.Groups[1].Value, System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out v) ? v : fallback;
        }

        private static string EscapeJson(string s)
        {
            if (string.IsNullOrEmpty(s)) return "";
            return s.Replace("\\", "\\\\").Replace("\"", "\\\"").Replace("\r", "\\r").Replace("\n", "\\n").Replace("\t", "\\t");
        }

        public void Stop()
        {
            _running = false;
            try
            {
                if (_guidPtr != IntPtr.Zero) WSASetService(ref _serviceQuery, RNRSERVICE_DELETE, 0);
            }
            catch { }
            try
            {
                if (_listenSock != INVALID_SOCKET)
                {
                    closesocket(_listenSock);
                    _listenSock = INVALID_SOCKET;
                }
            }
            catch { }
            FreeServiceBuffers();
        }

        private void FreeServiceBuffers()
        {
            if (_sockAddrPtr != IntPtr.Zero) { Marshal.FreeHGlobal(_sockAddrPtr); _sockAddrPtr = IntPtr.Zero; }
            if (_csaPtr != IntPtr.Zero) { Marshal.FreeHGlobal(_csaPtr); _csaPtr = IntPtr.Zero; }
            if (_guidPtr != IntPtr.Zero) { Marshal.FreeHGlobal(_guidPtr); _guidPtr = IntPtr.Zero; }
            if (_namePtr != IntPtr.Zero) { Marshal.FreeHGlobal(_namePtr); _namePtr = IntPtr.Zero; }
        }

        [StructLayout(LayoutKind.Sequential, Pack = 1)]
        private struct SOCKADDR_BTH
        {
            public ushort addressFamily;
            public ulong btAddr;
            public Guid serviceClassId;
            public uint port;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct SOCKET_ADDRESS
        {
            public IntPtr lpSockaddr;
            public int iSockaddrLength;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct CSADDR_INFO
        {
            public SOCKET_ADDRESS LocalAddr;
            public SOCKET_ADDRESS RemoteAddr;
            public int iSocketType;
            public int iProtocol;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct WSAQUERYSET
        {
            public int dwSize;
            public IntPtr lpszServiceInstanceName;
            public IntPtr lpServiceClassId;
            public IntPtr lpVersion;
            public IntPtr lpszComment;
            public int dwNameSpace;
            public IntPtr lpNSProviderId;
            public IntPtr lpszContext;
            public int dwNumberOfProtocols;
            public IntPtr lpafpProtocols;
            public IntPtr lpszQueryString;
            public int dwNumberOfCsAddrs;
            public IntPtr lpcsaBuffer;
            public int dwOutputFlags;
            public IntPtr lpBlob;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct WSADATA
        {
            public ushort wVersion;
            public ushort wHighVersion;
            [MarshalAs(UnmanagedType.ByValArray, SizeConst = 257)]
            public byte[] szDescription;
            [MarshalAs(UnmanagedType.ByValArray, SizeConst = 129)]
            public byte[] szSystemStatus;
            public ushort iMaxSockets;
            public ushort iMaxUdpDg;
            public IntPtr lpVendorInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct POINT { public int X; public int Y; }

        [DllImport("ws2_32.dll")] private static extern int WSAStartup(ushort wVersionRequested, out WSADATA lpWSAData);
        [DllImport("ws2_32.dll")] private static extern IntPtr socket(int af, int type, int protocol);
        [DllImport("ws2_32.dll")] private static extern int bind(IntPtr s, IntPtr name, int namelen);
        [DllImport("ws2_32.dll")] private static extern int getsockname(IntPtr s, IntPtr name, ref int namelen);
        [DllImport("ws2_32.dll")] private static extern int listen(IntPtr s, int backlog);
        [DllImport("ws2_32.dll")] private static extern IntPtr accept(IntPtr s, IntPtr addr, IntPtr addrlen);
        [DllImport("ws2_32.dll")] private static extern int recv(IntPtr s, byte[] buf, int len, int flags);
        [DllImport("ws2_32.dll")] private static extern int send(IntPtr s, byte[] buf, int len, int flags);
        [DllImport("ws2_32.dll")] private static extern int closesocket(IntPtr s);
        [DllImport("ws2_32.dll")] private static extern int setsockopt(IntPtr s, int level, int optname, ref int optval, int optlen);
        [DllImport("ws2_32.dll")] private static extern int WSAGetLastError();
        [DllImport("ws2_32.dll", CharSet = CharSet.Unicode)]
        private static extern int WSASetService(ref WSAQUERYSET lpqsRegInfo, int essOperation, int dwControlFlags);

        [DllImport("user32.dll")] private static extern bool GetCursorPos(out POINT lpPoint);
        [DllImport("user32.dll")] private static extern bool SetCursorPos(int X, int Y);
        [DllImport("user32.dll")] private static extern void mouse_event(uint dwFlags, uint dx, uint dy, uint dwData, UIntPtr dwExtraInfo);
    }
}
