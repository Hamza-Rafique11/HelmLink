using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Text;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Win32;

namespace HelmLinkSetup
{
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new SetupWizardForm());
        }
    }

    internal sealed class SetupWizardForm : Form
    {
        private const string AppName = "HelmLink";
        private const string AppVersion = "2.1.0";
        private const string ResourceName = "HelmLink.payload.zip";

        private readonly string[] _stepNames =
        {
            "Welcome",
            "License",
            "Destination",
            "Components",
            "Ready",
            "Installing",
            "Finish"
        };

        private int _step = 0;
        private bool _installing = false;
        private bool _installedOk = false;

        private Panel _sidebar;
        private Panel _contentHost;
        private Panel[] _pages;
        private Button _backBtn;
        private Button _nextBtn;
        private Button _cancelBtn;

        // Page 2: License
        private RadioButton _acceptRadio;
        private RadioButton _declineRadio;

        // Page 3: Destination
        private TextBox _pathBox;
        private Label _spaceLabel;

        // Page 4: Components & Permissions
        private CheckBox _chkServer;
        private CheckBox _chkDesktop;
        private CheckBox _chkLauncher;
        private CheckBox _chkDesktopShortcut;
        private CheckBox _chkStartMenu;
        private CheckBox _chkFirewall;
        private CheckBox _chkStartup;

        // Page 5: Summary
        private TextBox _summaryBox;

        // Page 6: Installing
        private Label _installPhaseLabel;
        private Label _installPercentLabel;
        private ProgressBar _progressBar;
        private TextBox _installLogBox;

        // Page 7: Finish
        private CheckBox _launchNowCheck;

        public SetupWizardForm()
        {
            Text = "HelmLink v" + AppVersion + " — Setup Wizard";
            Size = new Size(760, 520);
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(11, 17, 24);
            ForeColor = Color.FromArgb(238, 244, 250);
            Font = new Font("Segoe UI", 9.5f);

            try
            {
                Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch { }

            BuildLayout();
            BuildPages();
            GoToStep(0);

            FormClosing += (s, e) =>
            {
                if (_installing)
                {
                    e.Cancel = true;
                    MessageBox.Show("Installation is in progress. Please wait until it finishes.", AppName + " Setup", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                }
            };
        }

        private void BuildLayout()
        {
            _sidebar = new Panel
            {
                Dock = DockStyle.Left,
                Width = 205,
                BackColor = Color.FromArgb(15, 24, 35)
            };
            _sidebar.Paint += PaintSidebar;

            var bottomBar = new Panel
            {
                Dock = DockStyle.Bottom,
                Height = 60,
                BackColor = Color.FromArgb(16, 24, 34)
            };
            var sep = new Panel
            {
                Dock = DockStyle.Top,
                Height = 1,
                BackColor = Color.FromArgb(36, 52, 71)
            };
            bottomBar.Controls.Add(sep);

            _backBtn = MakeButton("< Back", new Point(250, 15), new Size(92, 32), false);
            _backBtn.Click += (s, e) => { if (_step > 0 && !_installing) GoToStep(_step - 1); };

            _nextBtn = MakeButton("Next >", new Point(350, 15), new Size(106, 32), true);
            _nextBtn.Click += async (s, e) => await OnNextClickedAsync();

            _cancelBtn = MakeButton("Cancel", new Point(468, 15), new Size(88, 32), false);
            _cancelBtn.Click += (s, e) =>
            {
                if (_installing) return;
                if (_installedOk || MessageBox.Show("Are you sure you want to cancel HelmLink Setup?", AppName + " Setup", MessageBoxButtons.YesNo, MessageBoxIcon.Question) == DialogResult.Yes)
                {
                    Close();
                }
            };

            bottomBar.Controls.AddRange(new Control[] { _backBtn, _nextBtn, _cancelBtn });

            _contentHost = new Panel
            {
                Dock = DockStyle.Fill,
                BackColor = Color.FromArgb(11, 17, 24),
                Padding = new Padding(26, 22, 26, 16)
            };

            Controls.Add(_contentHost);
            Controls.Add(bottomBar);
            Controls.Add(_sidebar);
        }

        private void PaintSidebar(object sender, PaintEventArgs e)
        {
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            using (var brush = new LinearGradientBrush(
                new Rectangle(0, 0, _sidebar.Width, _sidebar.Height),
                Color.FromArgb(14, 28, 44),
                Color.FromArgb(9, 15, 22),
                90f))
            {
                g.FillRectangle(brush, 0, 0, _sidebar.Width, _sidebar.Height);
            }

            // Right accent border
            using (var pen = new Pen(Color.FromArgb(36, 52, 71), 1))
                g.DrawLine(pen, _sidebar.Width - 1, 0, _sidebar.Width - 1, _sidebar.Height);

            // Painted HelmLink emblem
            int cx = 50, cy = 48;
            using (var pen = new Pen(Color.FromArgb(56, 189, 248), 3f))
            {
                g.DrawEllipse(pen, cx - 18, cy - 18, 36, 36);
                for (int i = 0; i < 8; i++)
                {
                    double a = i * Math.PI / 4.0;
                    g.DrawLine(pen,
                        cx + (float)(Math.Cos(a) * 10), cy + (float)(Math.Sin(a) * 10),
                        cx + (float)(Math.Cos(a) * 24), cy + (float)(Math.Sin(a) * 24));
                }
            }
            using (var hub = new SolidBrush(Color.FromArgb(56, 189, 248)))
                g.FillEllipse(hub, cx - 5, cy - 5, 10, 10);

            using (var titleFont = new Font("Segoe UI", 14f, FontStyle.Bold))
            using (var subFont = new Font("Segoe UI", 8.5f))
            using (var white = new SolidBrush(Color.FromArgb(238, 244, 250)))
            using (var muted = new SolidBrush(Color.FromArgb(143, 163, 184)))
            {
                g.DrawString("HelmLink", titleFont, white, 82, 29);
                g.DrawString("v" + AppVersion + " • x64", subFont, muted, 84, 53);
            }

            // Step checklist
            int y = 112;
            using (var stepFont = new Font("Segoe UI", 9.3f))
            using (var boldFont = new Font("Segoe UI", 9.3f, FontStyle.Bold))
            {
                for (int i = 0; i < _stepNames.Length; i++)
                {
                    bool done = i < _step || (_installedOk && i == _step);
                    bool active = i == _step;
                    Color dotColor = done ? Color.FromArgb(52, 211, 153) : active ? Color.FromArgb(56, 189, 248) : Color.FromArgb(65, 85, 108);
                    Color txtColor = active ? Color.FromArgb(238, 244, 250) : done ? Color.FromArgb(180, 228, 208) : Color.FromArgb(120, 140, 162);

                    using (var b = new SolidBrush(dotColor))
                        g.FillEllipse(b, 26, y + 4, 10, 10);
                    using (var tb = new SolidBrush(txtColor))
                        g.DrawString((i + 1) + ". " + _stepNames[i], active ? boldFont : stepFont, tb, 46, y);
                    y += 36;
                }
            }

            using (var footFont = new Font("Segoe UI", 7.8f))
            using (var muted = new SolidBrush(Color.FromArgb(100, 120, 142)))
            {
                g.DrawString("Self-Hosted E2EE Suite\nZero Telemetry • Hardened", footFont, muted, 24, _sidebar.Height - 48);
            }
        }

        private void BuildPages()
        {
            _pages = new Panel[7];
            for (int i = 0; i < 7; i++)
            {
                _pages[i] = new Panel { Dock = DockStyle.Fill, Visible = false, BackColor = Color.FromArgb(11, 17, 24) };
                _contentHost.Controls.Add(_pages[i]);
            }

            // ----- Page 0: Welcome -----
            AddHeading(_pages[0], "Welcome to HelmLink Setup", "End-to-End Encrypted Self-Hosted Remote Control");
            var wBody = new Label
            {
                Location = new Point(0, 82),
                Size = new Size(495, 290),
                ForeColor = Color.FromArgb(203, 216, 230),
                Text =
                    "This wizard will install HelmLink v" + AppVersion + " on your computer, including:\n\n" +
                    "  •  One-Point HelmLink Launcher — start everything with one click\n" +
                    "  •  Hardened Self-Hosted Signaling Server + Web/Mobile PWA\n" +
                    "  •  Bundled Node.js Runtime — works without separate command-line tools\n" +
                    "  •  HelmLink Desktop Host App — screen, mouse, keyboard, clipboard & files\n\n" +
                    "Security highlights:\n" +
                    "  •  Locally locked Ed25519 root key pinning (immune to server spoofing)\n" +
                    "  •  Local OS-encrypted host policy (Windows DPAPI vault)\n" +
                    "  •  100% private — zero external telemetry, zero third-party billing\n\n" +
                    "Click Next to continue."
            };
            _pages[0].Controls.Add(wBody);

            // ----- Page 1: License -----
            AddHeading(_pages[1], "License & Security Notice", "Please read the following information before continuing.");
            var licBox = new TextBox
            {
                Location = new Point(0, 74),
                Size = new Size(495, 220),
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(18, 27, 38),
                ForeColor = Color.FromArgb(203, 216, 230),
                BorderStyle = BorderStyle.FixedSingle,
                Font = new Font("Consolas", 8.8f),
                Text =
                    "HELMLINK SELF-HOSTED EDITION — TERMS & SECURITY NOTICE\r\n" +
                    "======================================================\r\n\r\n" +
                    "1. PRIVACY & OWNERSHIP\r\n" +
                    "   HelmLink runs 100% on your own machine or self-hosted server.\r\n" +
                    "   No account credentials, screen frames, keystrokes, clipboard data,\r\n" +
                    "   or files are transmitted to any third-party developer server.\r\n\r\n" +
                    "2. REMOTE CONTROL PERMISSIONS\r\n" +
                    "   HelmLink Desktop captures your screen and injects input ONLY for\r\n" +
                    "   cryptographically verified devices approved by you, and ONLY when\r\n" +
                    "   your local OS-vault policy permits it.\r\n\r\n" +
                    "3. OPTIONAL WINDOWS FIREWALL RULE\r\n" +
                    "   If selected on the Components screen, Setup adds an inbound rule\r\n" +
                    "   for TCP Port 8080 so your phone on the same Wi-Fi network can open\r\n" +
                    "   the HelmLink Web/PWA client.\r\n\r\n" +
                    "4. WARRANTY DISCLAIMER\r\n" +
                    "   Provided AS-IS without warranty of any kind. Always use strong\r\n" +
                    "   passwords and only approve devices you personally own."
            };
            _acceptRadio = new RadioButton { Text = "I accept the agreement", Location = new Point(2, 306), AutoSize = true };
            _declineRadio = new RadioButton { Text = "I do not accept the agreement", Location = new Point(2, 332), AutoSize = true, Checked = true };
            _acceptRadio.CheckedChanged += (s, e) => UpdateButtons();
            _pages[1].Controls.AddRange(new Control[] { licBox, _acceptRadio, _declineRadio });

            // ----- Page 2: Destination -----
            AddHeading(_pages[2], "Select Destination Location", "Where should HelmLink be installed?");
            var dstLabel = new Label
            {
                Text = "Setup will install HelmLink into the following folder.\nTo choose a different folder, click Browse.",
                Location = new Point(0, 80),
                Size = new Size(495, 42),
                ForeColor = Color.FromArgb(203, 216, 230)
            };
            _pathBox = new TextBox
            {
                Text = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), AppName),
                Location = new Point(0, 134),
                Size = new Size(392, 28),
                BackColor = Color.FromArgb(18, 27, 38),
                ForeColor = Color.FromArgb(238, 244, 250),
                BorderStyle = BorderStyle.FixedSingle
            };
            _pathBox.TextChanged += (s, e) => UpdateSpaceInfo();
            var browseBtn = MakeButton("Browse...", new Point(402, 132), new Size(92, 28), false);
            browseBtn.Click += (s, e) =>
            {
                using (var dlg = new FolderBrowserDialog { Description = "Choose HelmLink installation folder", SelectedPath = _pathBox.Text })
                {
                    if (dlg.ShowDialog(this) == DialogResult.OK)
                    {
                        string chosen = dlg.SelectedPath;
                        if (!chosen.EndsWith(AppName, StringComparison.OrdinalIgnoreCase))
                            chosen = Path.Combine(chosen, AppName);
                        _pathBox.Text = chosen;
                    }
                }
            };
            _spaceLabel = new Label
            {
                Location = new Point(0, 182),
                Size = new Size(495, 48),
                ForeColor = Color.FromArgb(143, 163, 184)
            };
            _pages[2].Controls.AddRange(new Control[] { dstLabel, _pathBox, browseBtn, _spaceLabel });
            UpdateSpaceInfo();

            // ----- Page 3: Components & Permissions -----
            AddHeading(_pages[3], "Select Components & Permissions", "Choose features, shortcuts, and Windows system permissions.");
            _chkServer = new CheckBox { Text = "HelmLink Self-Hosted Server, Web/PWA & Bundled Node.js (Required)", Location = new Point(2, 78), AutoSize = true, Checked = true, Enabled = false };
            _chkDesktop = new CheckBox { Text = "HelmLink Desktop Host App (Screen, Mouse, Keyboard & File Host)", Location = new Point(2, 108), AutoSize = true, Checked = true };
            _chkLauncher = new CheckBox { Text = "One-Point HelmLink Launcher GUI (Zero commands required)", Location = new Point(2, 138), AutoSize = true, Checked = true, Enabled = false };

            var permHead = new Label { Text = "Shortcuts & Windows Permissions:", Font = new Font("Segoe UI", 9.5f, FontStyle.Bold), ForeColor = Color.FromArgb(56, 189, 248), Location = new Point(0, 182), AutoSize = true };
            _chkDesktopShortcut = new CheckBox { Text = "Create a Desktop shortcut (HelmLink)", Location = new Point(2, 210), AutoSize = true, Checked = true };
            _chkStartMenu = new CheckBox { Text = "Create Start Menu folder & Uninstaller shortcut", Location = new Point(2, 238), AutoSize = true, Checked = true };
            _chkFirewall = new CheckBox { Text = "Allow TCP Port 8080 in Windows Firewall (lets your phone connect over Wi-Fi)", Location = new Point(2, 266), AutoSize = true, Checked = true };
            _chkStartup = new CheckBox { Text = "Start HelmLink automatically when Windows starts (minimized to tray)", Location = new Point(2, 294), AutoSize = true, Checked = false };

            _pages[3].Controls.AddRange(new Control[]
            {
                _chkServer, _chkDesktop, _chkLauncher,
                permHead, _chkDesktopShortcut, _chkStartMenu, _chkFirewall, _chkStartup
            });

            // ----- Page 4: Ready -----
            AddHeading(_pages[4], "Ready to Install", "Review your installation settings and click Install to begin.");
            _summaryBox = new TextBox
            {
                Location = new Point(0, 78),
                Size = new Size(495, 265),
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(18, 27, 38),
                ForeColor = Color.FromArgb(203, 216, 230),
                BorderStyle = BorderStyle.FixedSingle,
                Font = new Font("Consolas", 9.2f)
            };
            _pages[4].Controls.Add(_summaryBox);

            // ----- Page 5: Installing -----
            AddHeading(_pages[5], "Installing HelmLink...", "Please wait while Setup unpacks and configures HelmLink.");
            _installPhaseLabel = new Label
            {
                Text = "Preparing installation...",
                Location = new Point(0, 78),
                Size = new Size(410, 22),
                ForeColor = Color.FromArgb(238, 244, 250)
            };
            _installPercentLabel = new Label
            {
                Text = "0%",
                Location = new Point(420, 74),
                Size = new Size(75, 26),
                TextAlign = ContentAlignment.MiddleRight,
                Font = new Font("Segoe UI", 12f, FontStyle.Bold),
                ForeColor = Color.FromArgb(56, 189, 248)
            };
            _progressBar = new ProgressBar
            {
                Location = new Point(0, 108),
                Size = new Size(495, 22),
                Maximum = 100
            };
            _installLogBox = new TextBox
            {
                Location = new Point(0, 144),
                Size = new Size(495, 220),
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(7, 11, 16),
                ForeColor = Color.FromArgb(165, 243, 252),
                BorderStyle = BorderStyle.FixedSingle,
                Font = new Font("Consolas", 8.4f)
            };
            _pages[5].Controls.AddRange(new Control[] { _installPhaseLabel, _installPercentLabel, _progressBar, _installLogBox });

            // ----- Page 6: Finish -----
            AddHeading(_pages[6], "HelmLink Setup Complete", "HelmLink has been successfully installed on your computer.");
            var finText = new Label
            {
                Location = new Point(0, 82),
                Size = new Size(495, 130),
                ForeColor = Color.FromArgb(203, 216, 230),
                Text =
                    "Installation finished cleanly!\n\n" +
                    "You can start HelmLink anytime using the Desktop or Start Menu shortcut —\n" +
                    "the One-Point Launcher will automatically start your local encrypted server\n" +
                    "and open the Desktop app without typing any commands."
            };
            _launchNowCheck = new CheckBox
            {
                Text = "Launch HelmLink now",
                Location = new Point(2, 226),
                AutoSize = true,
                Checked = true,
                Font = new Font("Segoe UI", 10f, FontStyle.Bold),
                ForeColor = Color.FromArgb(52, 211, 153)
            };
            _pages[6].Controls.AddRange(new Control[] { finText, _launchNowCheck });
        }

        private void AddHeading(Panel page, string title, string subtitle)
        {
            page.Controls.Add(new Label
            {
                Text = title,
                Font = new Font("Segoe UI", 15f, FontStyle.Bold),
                ForeColor = Color.FromArgb(238, 244, 250),
                Location = new Point(0, 0),
                AutoSize = true
            });
            page.Controls.Add(new Label
            {
                Text = subtitle,
                Font = new Font("Segoe UI", 9.3f),
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(1, 32),
                AutoSize = true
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
                Font = new Font("Segoe UI", 9.2f, primary ? FontStyle.Bold : FontStyle.Regular)
            };
            b.FlatAppearance.BorderColor = primary ? Color.FromArgb(56, 189, 248) : Color.FromArgb(43, 63, 87);
            b.FlatAppearance.BorderSize = 1;
            return b;
        }

        private void UpdateSpaceInfo()
        {
            try
            {
                string root = Path.GetPathRoot(_pathBox.Text.Trim());
                if (!string.IsNullOrEmpty(root))
                {
                    var di = new DriveInfo(root);
                    double freeGb = di.AvailableFreeSpace / (1024.0 * 1024.0 * 1024.0);
                    _spaceLabel.Text = string.Format("Estimated space required: ~420 MB\nAvailable space on {0}: {1:F1} GB", root, freeGb);
                    return;
                }
            }
            catch { }
            _spaceLabel.Text = "Estimated space required: ~420 MB";
        }

        private void GoToStep(int step)
        {
            _step = step;
            for (int i = 0; i < _pages.Length; i++) _pages[i].Visible = (i == _step);
            if (_step == 4) BuildSummary();
            _sidebar.Invalidate();
            UpdateButtons();
        }

        private void BuildSummary()
        {
            var sb = new StringBuilder();
            sb.AppendLine("Destination Folder:");
            sb.AppendLine("  " + _pathBox.Text.Trim());
            sb.AppendLine();
            sb.AppendLine("Components to Install:");
            sb.AppendLine("  [x] HelmLink Server + Web/Mobile PWA + Bundled Node.js");
            sb.AppendLine("  [" + (_chkDesktop.Checked ? "x" : " ") + "] HelmLink Desktop Host Application");
            sb.AppendLine("  [x] One-Point HelmLink Launcher GUI");
            sb.AppendLine();
            sb.AppendLine("Additional Tasks & Permissions:");
            sb.AppendLine("  [" + (_chkDesktopShortcut.Checked ? "x" : " ") + "] Create Desktop Shortcut");
            sb.AppendLine("  [" + (_chkStartMenu.Checked ? "x" : " ") + "] Create Start Menu Shortcuts & Uninstaller");
            sb.AppendLine("  [" + (_chkFirewall.Checked ? "x" : " ") + "] Add Windows Firewall Inbound Rule (TCP 8080)");
            sb.AppendLine("  [" + (_chkStartup.Checked ? "x" : " ") + "] Launch HelmLink at Windows Startup");
            _summaryBox.Text = sb.ToString();
        }

        private void UpdateButtons()
        {
            _backBtn.Visible = _step > 0 && _step < 5;
            _cancelBtn.Visible = _step < 6;
            _cancelBtn.Enabled = !_installing;
            _backBtn.Enabled = !_installing;

            if (_step == 1)
            {
                _nextBtn.Text = "Next >";
                _nextBtn.Enabled = _acceptRadio.Checked;
            }
            else if (_step == 4)
            {
                _nextBtn.Text = "Install";
                _nextBtn.Enabled = true;
            }
            else if (_step == 5)
            {
                _nextBtn.Text = "Installing...";
                _nextBtn.Enabled = false;
            }
            else if (_step == 6)
            {
                _nextBtn.Text = "Finish";
                _nextBtn.Enabled = true;
            }
            else
            {
                _nextBtn.Text = "Next >";
                _nextBtn.Enabled = true;
            }
        }

        private async Task OnNextClickedAsync()
        {
            if (_step == 2)
            {
                string dest = _pathBox.Text.Trim();
                if (string.IsNullOrWhiteSpace(dest) || !Path.IsPathRooted(dest))
                {
                    MessageBox.Show("Please enter a valid full installation path.", AppName + " Setup", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                    return;
                }
            }

            if (_step == 4)
            {
                GoToStep(5);
                await RunInstallationAsync();
                return;
            }

            if (_step == 6)
            {
                if (_launchNowCheck.Checked)
                {
                    string launcher = Path.Combine(_pathBox.Text.Trim(), "HelmLink-Launcher.exe");
                    if (File.Exists(launcher))
                    {
                        // Launch via explorer.exe so it drops out of the elevated installer token into the normal user desktop session
                        try { Process.Start("explorer.exe", "\"" + launcher + "\""); } catch { }
                    }
                }
                Close();
                return;
            }

            GoToStep(_step + 1);
        }

        private void LogInstall(string phase, int pct, string detail = null)
        {
            if (InvokeRequired)
            {
                BeginInvoke((Action)(() => LogInstall(phase, pct, detail)));
                return;
            }
            _installPhaseLabel.Text = phase;
            _installPercentLabel.Text = pct + "%";
            _progressBar.Value = Math.Max(0, Math.Min(100, pct));
            if (!string.IsNullOrEmpty(detail))
                _installLogBox.AppendText(detail + Environment.NewLine);
        }

        private async Task RunInstallationAsync()
        {
            _installing = true;
            UpdateButtons();
            string dest = _pathBox.Text.Trim();
            bool includeDesktop = _chkDesktop.Checked;
            bool createDesktopLnk = _chkDesktopShortcut.Checked;
            bool createStartMenu = _chkStartMenu.Checked;
            bool addFirewall = _chkFirewall.Checked;
            bool addStartup = _chkStartup.Checked;

            try
            {
                await Task.Run(() =>
                {
                    LogInstall("Stopping any running HelmLink instances...", 4, "[setup] Closing existing HelmLink processes...");
                    foreach (var name in new[] { "HelmLink-Launcher", "HelmLink" })
                    {
                        foreach (var p in Process.GetProcessesByName(name))
                        {
                            try { p.Kill(); p.WaitForExit(1500); } catch { }
                        }
                    }

                    Directory.CreateDirectory(dest);
                    LogInstall("Opening embedded package...", 8, "[setup] Target directory: " + dest);

                    using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(ResourceName))
                    {
                        if (stream == null) throw new Exception("Embedded payload resource not found: " + ResourceName);
                        using (var archive = new ZipArchive(stream, ZipArchiveMode.Read))
                        {
                            var entries = new List<ZipArchiveEntry>();
                            foreach (var e in archive.Entries)
                            {
                                if (string.IsNullOrEmpty(e.Name)) continue;
                                string normName = e.FullName.Replace('\\', '/');
                                if (!includeDesktop && normName.StartsWith("desktop-app/", StringComparison.OrdinalIgnoreCase)) continue;
                                entries.Add(e);
                            }

                            int total = Math.Max(1, entries.Count);
                            int done = 0;
                            string destFull = Path.GetFullPath(dest);
                            if (!destFull.EndsWith("\\")) destFull += "\\";

                            foreach (var entry in entries)
                            {
                                string rel = entry.FullName.Replace('/', '\\');
                                string outPath = Path.GetFullPath(Path.Combine(destFull, rel));
                                if (!outPath.StartsWith(destFull, StringComparison.OrdinalIgnoreCase))
                                    throw new Exception("Unsafe archive path detected: " + entry.FullName);

                                Directory.CreateDirectory(Path.GetDirectoryName(outPath));
                                entry.ExtractToFile(outPath, true);
                                done++;

                                if (done % 15 == 0 || done == total)
                                {
                                    int pct = 10 + (int)((done * 72.0) / total);
                                    LogInstall("Extracting (" + done + " / " + total + "): " + entry.Name, pct,
                                        done % 60 == 0 || done == total ? "[extract] " + entry.FullName : null);
                                }
                            }
                        }
                    }

                    string launcherExe = Path.Combine(dest, "HelmLink-Launcher.exe");
                    string uninstExe = Path.Combine(dest, "Uninstall HelmLink.exe");
                    string iconPath = Path.Combine(dest, "icon.ico");

                    if (createDesktopLnk)
                    {
                        LogInstall("Creating Desktop shortcut...", 86, "[shortcut] Creating Desktop shortcut -> HelmLink.lnk");
                        string desktopDir = Environment.GetFolderPath(Environment.SpecialFolder.CommonDesktopDirectory);
                        CreateShortcut(Path.Combine(desktopDir, "HelmLink.lnk"), launcherExe, "", dest, iconPath, "HelmLink One-Point Launcher");
                    }

                    if (createStartMenu)
                    {
                        LogInstall("Creating Start Menu entries...", 90, "[shortcut] Creating Start Menu folder...");
                        string smDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonStartMenu), "Programs", "HelmLink");
                        Directory.CreateDirectory(smDir);
                        CreateShortcut(Path.Combine(smDir, "HelmLink.lnk"), launcherExe, "", dest, iconPath, "HelmLink One-Point Launcher");
                        CreateShortcut(Path.Combine(smDir, "Uninstall HelmLink.lnk"), uninstExe, "", dest, iconPath, "Uninstall HelmLink");
                    }

                    if (addFirewall)
                    {
                        LogInstall("Configuring Windows Firewall rules...", 93, "[firewall] Adding inbound rules for TCP 8080, UDP 48080, Tailscale (100.64.0.0/10) & Desktop WebRTC...");
                        RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink LAN Server\"");
                        RunHidden("netsh", "advfirewall firewall add rule name=\"HelmLink LAN Server\" dir=in action=allow protocol=TCP localport=8080 profile=private,domain");
                        RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink Tailscale Server\"");
                        RunHidden("netsh", "advfirewall firewall add rule name=\"HelmLink Tailscale Server\" dir=in action=allow protocol=TCP localport=8080 remoteip=100.64.0.0/10 profile=any");
                        RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink LAN Discovery\"");
                        RunHidden("netsh", "advfirewall firewall add rule name=\"HelmLink LAN Discovery\" dir=in action=allow protocol=UDP localport=48080 profile=private,domain");
                        string desktopExePath = Path.Combine(dest, "desktop-app", "HelmLink.exe");
                        if (File.Exists(desktopExePath))
                        {
                            RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink Desktop Host\"");
                            RunHidden("netsh", "advfirewall firewall add rule name=\"HelmLink Desktop Host\" dir=in action=allow program=\"" + desktopExePath + "\" profile=private,domain");
                        }
                    }

                    if (addStartup)
                    {
                        LogInstall("Configuring Windows startup...", 95, "[startup] Registering HelmLink Launcher in HKCU Run...");
                        using (var run = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true))
                        {
                            if (run != null) run.SetValue("HelmLink", "\"" + launcherExe + "\" --hidden");
                        }
                    }

                    LogInstall("Registering Windows Apps & Features entry...", 98, "[registry] Writing Uninstall metadata...");
                    using (var key = Registry.LocalMachine.CreateSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\HelmLink"))
                    {
                        key.SetValue("DisplayName", AppName);
                        key.SetValue("DisplayVersion", AppVersion);
                        key.SetValue("Publisher", "HelmLink Self-Hosted");
                        key.SetValue("InstallLocation", dest);
                        key.SetValue("DisplayIcon", iconPath);
                        key.SetValue("UninstallString", "\"" + uninstExe + "\"");
                        key.SetValue("NoModify", 1, RegistryValueKind.DWord);
                        key.SetValue("NoRepair", 1, RegistryValueKind.DWord);
                    }

                    LogInstall("Installation completed successfully!", 100, "[done] HelmLink v" + AppVersion + " is ready.");
                });

                _installedOk = true;
                _installing = false;
                GoToStep(6);
            }
            catch (Exception ex)
            {
                _installing = false;
                LogInstall("Installation failed", 0, "[ERROR] " + ex.Message);
                MessageBox.Show("Installation failed:\n" + ex.Message, AppName + " Setup", MessageBoxButtons.OK, MessageBoxIcon.Error);
                UpdateButtons();
            }
        }

        private static void CreateShortcut(string shortcutPath, string targetPath, string args, string workDir, string iconPath, string desc)
        {
            Type t = Type.GetTypeFromProgID("WScript.Shell");
            dynamic shell = Activator.CreateInstance(t);
            dynamic lnk = shell.CreateShortcut(shortcutPath);
            lnk.TargetPath = targetPath;
            lnk.Arguments = args;
            lnk.WorkingDirectory = workDir;
            if (File.Exists(iconPath)) lnk.IconLocation = iconPath + ",0";
            lnk.Description = desc;
            lnk.Save();
        }

        private static void RunHidden(string exe, string args)
        {
            try
            {
                var p = Process.Start(new ProcessStartInfo(exe, args) { WindowStyle = ProcessWindowStyle.Hidden, CreateNoWindow = true });
                if (p != null) p.WaitForExit(4000);
            }
            catch { }
        }
    }
}
