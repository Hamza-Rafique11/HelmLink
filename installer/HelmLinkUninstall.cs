using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Windows.Forms;
using Microsoft.Win32;

namespace HelmLinkUninstall
{
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new UninstallForm());
        }
    }

    internal sealed class UninstallForm : Form
    {
        private readonly CheckBox _removeDataCheck;
        private readonly Label _statusLabel;
        private readonly ProgressBar _progress;
        private readonly Button _uninstallBtn;
        private readonly Button _cancelBtn;

        public UninstallForm()
        {
            Text = "Uninstall HelmLink";
            Size = new Size(460, 255);
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(11, 17, 24);
            ForeColor = Color.FromArgb(238, 244, 250);
            Font = new Font("Segoe UI", 9.5f);

            var title = new Label
            {
                Text = "Uninstall HelmLink v2.1.0",
                Font = new Font("Segoe UI", 13.5f, FontStyle.Bold),
                ForeColor = Color.FromArgb(56, 189, 248),
                Location = new Point(22, 18),
                AutoSize = true
            };
            var desc = new Label
            {
                Text = "This will stop HelmLink, remove shortcuts, firewall rules, and program files from your computer.",
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(22, 50),
                Size = new Size(400, 42)
            };
            _removeDataCheck = new CheckBox
            {
                Text = "Also delete saved account database & local device keys",
                Location = new Point(24, 100),
                AutoSize = true,
                ForeColor = Color.FromArgb(238, 244, 250)
            };
            _statusLabel = new Label
            {
                Text = "Ready to uninstall.",
                ForeColor = Color.FromArgb(143, 163, 184),
                Location = new Point(22, 134),
                AutoSize = true
            };
            _progress = new ProgressBar
            {
                Location = new Point(22, 158),
                Size = new Size(400, 12),
                Maximum = 100
            };

            _cancelBtn = new Button
            {
                Text = "Cancel",
                Location = new Point(242, 180),
                Size = new Size(86, 30),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(25, 37, 52),
                ForeColor = Color.FromArgb(238, 244, 250)
            };
            _cancelBtn.Click += (s, e) => Close();

            _uninstallBtn = new Button
            {
                Text = "Uninstall",
                Location = new Point(336, 180),
                Size = new Size(86, 30),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(153, 27, 27),
                ForeColor = Color.White,
                Font = new Font("Segoe UI", 9.3f, FontStyle.Bold)
            };
            _uninstallBtn.Click += (s, e) => RunUninstall();

            Controls.AddRange(new Control[] { title, desc, _removeDataCheck, _statusLabel, _progress, _cancelBtn, _uninstallBtn });
        }

        private void RunUninstall()
        {
            _uninstallBtn.Enabled = false;
            _cancelBtn.Enabled = false;
            string installDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\');

            try
            {
                _statusLabel.Text = "Stopping running HelmLink processes...";
                _progress.Value = 20;
                Application.DoEvents();
                KillProcess("HelmLink-Launcher");
                KillProcess("HelmLink");

                _statusLabel.Text = "Removing firewall rule & startup entries...";
                _progress.Value = 45;
                Application.DoEvents();
                RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink LAN Server\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink Tailscale Server\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink LAN Discovery\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"HelmLink Desktop Host\"");
                try
                {
                    using (var run = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true))
                    {
                        if (run != null) run.DeleteValue("HelmLink", false);
                    }
                }
                catch { }

                _statusLabel.Text = "Removing shortcuts and Apps & Features entry...";
                _progress.Value = 70;
                Application.DoEvents();
                DeleteFileSafe(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonDesktopDirectory), "HelmLink.lnk"));
                DeleteFileSafe(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "HelmLink.lnk"));
                DeleteDirSafe(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonStartMenu), "Programs", "HelmLink"));
                DeleteDirSafe(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.StartMenu), "Programs", "HelmLink"));

                try
                {
                    Registry.LocalMachine.DeleteSubKeyTree(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\HelmLink", false);
                }
                catch { }

                if (_removeDataCheck.Checked)
                {
                    DeleteDirSafe(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "HelmLink"));
                    DeleteDirSafe(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "HelmLink"));
                }

                _statusLabel.Text = "Scheduling removal of program directory...";
                _progress.Value = 100;
                Application.DoEvents();

                // Self-delete install folder after uninstaller exits
                string cmdArgs = "/C ping 127.0.0.1 -n 3 > nul & rmdir /S /Q \"" + installDir + "\"";
                Process.Start(new ProcessStartInfo("cmd.exe", cmdArgs)
                {
                    WindowStyle = ProcessWindowStyle.Hidden,
                    CreateNoWindow = true
                });

                MessageBox.Show("HelmLink has been uninstalled.", "Uninstall HelmLink", MessageBoxButtons.OK, MessageBoxIcon.Information);
                Close();
            }
            catch (Exception ex)
            {
                MessageBox.Show("Uninstall encountered an error:\n" + ex.Message, "Uninstall HelmLink", MessageBoxButtons.OK, MessageBoxIcon.Error);
                _uninstallBtn.Enabled = true;
                _cancelBtn.Enabled = true;
            }
        }

        private static void KillProcess(string name)
        {
            foreach (var p in Process.GetProcessesByName(name))
            {
                try { p.Kill(); p.WaitForExit(1500); } catch { }
            }
        }

        private static void RunHidden(string exe, string args)
        {
            try
            {
                var p = Process.Start(new ProcessStartInfo(exe, args) { WindowStyle = ProcessWindowStyle.Hidden, CreateNoWindow = true });
                if (p != null) p.WaitForExit(3000);
            }
            catch { }
        }

        private static void DeleteFileSafe(string p) { try { if (File.Exists(p)) File.Delete(p); } catch { } }
        private static void DeleteDirSafe(string d) { try { if (Directory.Exists(d)) Directory.Delete(d, true); } catch { } }
    }
}
