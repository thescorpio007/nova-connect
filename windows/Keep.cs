using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Security;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace NovaConnect
{
    /// <summary>
    /// Keeps Nova running: a small companion process restarts it at once if it ends or freezes, and a Windows scheduled
    /// task (every minute) brings both back if they were ended together. "Exit" is respected.
    /// </summary>
    static class Keep
    {
        public const string MutexName = "NovaConnect.A.HAMROUNI";
        const string TaskName = "Nova Connect keep running";
        const int FrozenAfter = 90;      // seconds without a sign of life

        [DllImport("kernel32.dll")] static extern ulong GetTickCount64();

        static string Folder
        {
            get
            {
                var d = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "NovaConnect");
                Directory.CreateDirectory(d);
                return d;
            }
        }
        static string Alive { get { return Path.Combine(Folder, "alive"); } }
        static string Closed { get { return Path.Combine(Folder, "closed"); } }
        static string Restarts { get { return Path.Combine(Folder, "restarts"); } }

        // ---------------------------------------------------------------- signs of life and "closed on purpose"

        public static void Beat()
        {
            try { File.WriteAllText(Alive, Process.GetCurrentProcess().Id.ToString()); } catch { }
        }

        /// <summary>Do not restart: for the given time, or (zero) until Nova is opened again.</summary>
        public static void Hold(TimeSpan time)
        {
            try { File.WriteAllText(Closed, (time == TimeSpan.Zero ? DateTime.MaxValue : DateTime.UtcNow + time).Ticks.ToString()); } catch { }
        }

        public static void Opened() { try { File.Delete(Closed); } catch { } }

        static bool Held()
        {
            try
            {
                long t;
                return File.Exists(Closed) && long.TryParse(File.ReadAllText(Closed), out t) && DateTime.UtcNow.Ticks < t;
            }
            catch { return false; }
        }

        static bool Running()
        {
            Mutex m;
            if (!Mutex.TryOpenExisting(MutexName, out m)) return false;
            m.Dispose();
            return true;
        }

        static bool Stale() { return File.Exists(Alive) && (DateTime.UtcNow - File.GetLastWriteTimeUtc(Alive)).TotalSeconds > FrozenAfter; }

        /// <summary>Still silent 20 seconds later (so that a computer that just woke up is not taken for frozen).</summary>
        static bool Frozen()
        {
            if (!Stale()) return false;
            Thread.Sleep(20000);
            return Stale() && Running();
        }

        static void KillFrozen()
        {
            try
            {
                var p = Process.GetProcessById(int.Parse(File.ReadAllText(Alive)));
                if (p.ProcessName.IndexOf("NovaConnect", StringComparison.OrdinalIgnoreCase) < 0) return;
                p.Kill();
                p.WaitForExit(5000);
                Logs.Event("restart", "", "Nova had stopped answering and was closed");
            }
            catch { }
        }

        /// <summary>At most 5 restarts in 10 minutes, so that a fault cannot loop for ever.</summary>
        static bool MayRestart()
        {
            try
            {
                var recent = new StringBuilder();
                int n = 0;
                if (File.Exists(Restarts))
                    foreach (var line in File.ReadAllLines(Restarts))
                    {
                        long t;
                        if (long.TryParse(line, out t) && DateTime.UtcNow.Ticks - t < TimeSpan.TicksPerMinute * 10) { recent.AppendLine(line); n++; }
                    }
                if (n >= 5) return false;
                recent.AppendLine(DateTime.UtcNow.Ticks.ToString());
                File.WriteAllText(Restarts, recent.ToString());
            }
            catch { }
            return true;
        }

        static void Launch()
        {
            if (!MayRestart()) return;
            try { Process.Start(new ProcessStartInfo(Application.ExecutablePath, "--tray --restarted") { UseShellExecute = true }); }
            catch (Exception e) { Logs.Event("error", "", "restart: " + e.Message); }
        }

        // ---------------------------------------------------------------- the companion and the scheduled task

        public static void StartCompanion()
        {
            try { Process.Start(new ProcessStartInfo(Application.ExecutablePath, "--guard " + Process.GetCurrentProcess().Id) { UseShellExecute = false }); }
            catch (Exception e) { Logs.Event("error", "", "companion: " + e.Message); }
        }

        /// <summary>Runs in the companion process (--guard).</summary>
        public static void Companion(string pid)
        {
            Process nova;
            try { nova = Process.GetProcessById(int.Parse(pid)); } catch { return; }
            while (!nova.WaitForExit(5000))
                if (Frozen()) KillFrozen();
            Thread.Sleep(1500);
            if (Running()) return;           // another Nova has taken over, with its own companion
            SystemProxy.Restore();
            if (!Held()) Launch();
        }

        /// <summary>Runs from the scheduled task (--keep).</summary>
        public static void FromTask()
        {
            if (Held()) return;
            if (Running())
            {
                if (!Frozen()) return;
                KillFrozen();
                Thread.Sleep(3000);
                if (Running()) return;
            }
            else
            {
                Thread.Sleep(5000);          // the companion goes first
                if (Running() || Held()) return;
            }
            // only if it was running since this computer started, or starts with Windows anyway
            bool sinceStart = File.Exists(Alive) && File.GetLastWriteTimeUtc(Alive) > DateTime.UtcNow - TimeSpan.FromMilliseconds(GetTickCount64());
            if (!sinceStart && !MainForm.Autostart) return;
            SystemProxy.Restore();
            Launch();
        }

        static int Schtasks(string arguments)
        {
            using (var p = Process.Start(new ProcessStartInfo("schtasks.exe", arguments) { UseShellExecute = false, CreateNoWindow = true }))
                return p.WaitForExit(20000) ? p.ExitCode : -1;
        }

        public static void InstallTask()
        {
            try
            {
                var user = SecurityElement.Escape(WindowsIdentity.GetCurrent().Name);
                var xml = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n"
                    + "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">"
                    + "<Triggers><TimeTrigger><Repetition><Interval>PT1M</Interval></Repetition><StartBoundary>2026-01-01T00:00:00</StartBoundary></TimeTrigger></Triggers>"
                    + "<Principals><Principal id=\"Author\"><UserId>" + user + "</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>"
                    // the Windows defaults would not run it on battery
                    + "<Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>"
                    + "<StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><StartWhenAvailable>true</StartWhenAvailable><ExecutionTimeLimit>PT5M</ExecutionTimeLimit></Settings>"
                    + "<Actions Context=\"Author\"><Exec><Command>" + SecurityElement.Escape(Application.ExecutablePath) + "</Command><Arguments>--keep</Arguments></Exec></Actions></Task>";
                var file = Path.Combine(Folder, "task.xml");
                File.WriteAllText(file, xml, Encoding.Unicode);
                int r = Schtasks("/Create /TN \"" + TaskName + "\" /XML \"" + file + "\" /F");
                if (r != 0) Logs.Event("error", "", "Windows did not accept the keep-running task (" + r + ")");
                File.Delete(file);
            }
            catch (Exception e) { Logs.Event("error", "", "keep-running task: " + e.Message); }
        }

        public static void RemoveTask() { try { Schtasks("/Delete /TN \"" + TaskName + "\" /F"); } catch { } }
    }
}
