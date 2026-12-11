using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace NovaConnect
{
    /// <summary>One internet connection of this computer.</summary>
    sealed class Link
    {
        public string Id = "", Name = "";
        public IPAddress Address;
        public int Index, Active, Fails, Connections, Failed;
        public long Capacity;                     // bytes per second measured by the line test, 0 = not tested
        public long Down, Up, LastBytes;
        public double Rate;                       // bytes per second, recent best (shown only)
        public bool Healthy = true;
        public DateTime BadUntil = DateTime.MinValue;
        public bool Usable { get { return Healthy && DateTime.Now >= BadUntil; } }
    }

    /// <summary>
    /// A proxy that only this computer can reach (127.0.0.1). Each new connection leaves through the adapter that is
    /// least busy, so many connections together use all lines. One single connection still uses one line.
    /// Nothing about the sites visited is written down.
    /// </summary>
    sealed class ShareProxy
    {
        readonly Func<List<Link>> links;
        TcpListener listener;
        readonly List<TcpClient> open = new List<TcpClient>();
        int turn;
        readonly object choosing = new object();
        public int Port { get; private set; }
        public bool SpreadLocal;                   // tests only: also spread connections to local addresses

        public ShareProxy(Func<List<Link>> links) { this.links = links; }

        public bool Running { get { return listener != null; } }

        public void Start(int port)
        {
            if (listener != null) return;
            for (int p = port; listener == null; p++)
            {
                try { var t = new TcpListener(IPAddress.Loopback, p); t.Start(256); listener = t; }
                catch (SocketException) { if (p >= port + 9) throw; }
            }
            Port = ((IPEndPoint)listener.LocalEndpoint).Port;
            var l = listener;
            new Thread(() =>
            {
                while (true)
                {
                    TcpClient c;
                    try { c = l.AcceptTcpClient(); }
                    catch { return; }
                    lock (open) open.Add(c);
                    var ignored = Task.Run(() => Serve(c));
                }
            }) { IsBackground = true }.Start();
        }

        public void Stop()
        {
            var l = listener;
            listener = null;
            if (l == null) return;
            try { l.Stop(); } catch { }
            lock (open) { foreach (var c in open) try { c.Close(); } catch { } open.Clear(); }
        }

        static async Task<bool> Within(Task t, int ms)
        {
            if (await Task.WhenAny(t, Task.Delay(ms)).ConfigureAwait(false) != t) return false;
            await t.ConfigureAwait(false);
            return true;
        }

        async Task Serve(TcpClient client)
        {
            TcpClient server = null;
            Link used = null;
            try
            {
                client.NoDelay = true;
                var cs = client.GetStream();
                var head = new byte[65536];
                int n = 0, end = -1;
                while (end < 0)
                {
                    var read = cs.ReadAsync(head, n, head.Length - n);
                    if (!await Within(read, 30000).ConfigureAwait(false) || read.Result == 0) return;
                    n += read.Result;
                    for (int i = Math.Max(3, n - read.Result); i < n; i++)
                        if (head[i] == '\n' && head[i - 1] == '\r' && head[i - 2] == '\n' && head[i - 3] == '\r') { end = i + 1; break; }
                    if (end < 0 && n == head.Length) return;
                }
                var text = Encoding.GetEncoding(28591).GetString(head, 0, end);
                var lines = text.Split(new[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries).ToList();
                var first = lines[0].Split(' ');
                if (first.Length < 3) return;
                bool tunnel = first[0] == "CONNECT";
                string host; int port;
                byte[] send = null;
                if (tunnel)
                {
                    int colon = first[1].LastIndexOf(':');
                    if (colon < 1 || !int.TryParse(first[1].Substring(colon + 1), out port)) return;
                    host = first[1].Substring(0, colon).Trim('[', ']');
                }
                else
                {
                    Uri u;
                    if (!Uri.TryCreate(first[1], UriKind.Absolute, out u) || u.Scheme != "http") return;
                    host = u.DnsSafeHost;
                    port = u.Port;
                    bool upgrade = lines.Any(x => x.StartsWith("Upgrade:", StringComparison.OrdinalIgnoreCase));
                    var kept = lines.Skip(1).Where(x => !x.StartsWith("Proxy-", StringComparison.OrdinalIgnoreCase)
                        && (upgrade || !x.StartsWith("Connection:", StringComparison.OrdinalIgnoreCase)));
                    // one request per connection, so the next site is never sent to this server
                    send = Encoding.GetEncoding(28591).GetBytes(first[0] + " " + u.PathAndQuery + " " + first[2] + "\r\n"
                        + string.Join("\r\n", kept.ToArray()) + "\r\n" + (upgrade ? "" : "Connection: close\r\n") + "\r\n");
                }

                var made = await Connect(host, port).ConfigureAwait(false);
                if (made == null)
                {
                    var no = Encoding.ASCII.GetBytes("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                    await cs.WriteAsync(no, 0, no.Length).ConfigureAwait(false);
                    return;
                }
                server = made.Item1;
                used = made.Item2;
                lock (open) open.Add(server);
                var ss = server.GetStream();
                if (tunnel)
                {
                    var ok = Encoding.ASCII.GetBytes("HTTP/1.1 200 Connection Established\r\n\r\n");
                    await cs.WriteAsync(ok, 0, ok.Length).ConfigureAwait(false);
                }
                else await ss.WriteAsync(send, 0, send.Length).ConfigureAwait(false);
                if (n > end) await ss.WriteAsync(head, end, n - end).ConfigureAwait(false);

                var link = used;
                var up = Pipe(cs, ss, server.Client, b => { if (link != null) Interlocked.Add(ref link.Up, b); });
                var down = Pipe(ss, cs, client.Client, b => { if (link != null) Interlocked.Add(ref link.Down, b); });
                await Task.WhenAll(up, down).ConfigureAwait(false);
            }
            catch { }   // a closed or reset connection is normal
            finally
            {
                if (used != null) Interlocked.Decrement(ref used.Active);
                lock (open) { open.Remove(client); if (server != null) open.Remove(server); }
                try { client.Close(); } catch { }
                try { if (server != null) server.Close(); } catch { }
            }
        }

        static async Task Pipe(Stream from, Stream to, Socket toSocket, Action<int> count)
        {
            var buf = new byte[65536];
            try
            {
                int n;
                while ((n = await from.ReadAsync(buf, 0, buf.Length).ConfigureAwait(false)) > 0)
                {
                    await to.WriteAsync(buf, 0, n).ConfigureAwait(false);
                    count(n);
                }
                toSocket.Shutdown(SocketShutdown.Send);
            }
            catch { try { toSocket.Close(); } catch { } }
        }

        /// <summary>Home addresses (router, NAS, printer) always take Windows' normal route.</summary>
        static bool Local(IPAddress a)
        {
            if (IPAddress.IsLoopback(a)) return true;
            if (a.AddressFamily != AddressFamily.InterNetwork) return a.IsIPv6LinkLocal;
            var b = a.GetAddressBytes();
            return b[0] == 10 || b[0] == 192 && b[1] == 168 || b[0] == 172 && b[1] >= 16 && b[1] < 32 || b[0] == 169 && b[1] == 254 || b[0] >= 224;
        }

        /// <summary>
        /// Takes the least busy link and counts the connection at once, so that many connections starting together
        /// are spread out. A line that tested slower carries fewer, but always at least one in five.
        /// </summary>
        Link Take(List<Link> tried)
        {
            lock (choosing)
            {
                var all = links().Where(x => x.Usable && !tried.Contains(x)).ToList();
                if (all.Count == 0) return null;
                double top = Math.Max(1, all.Max(x => x.Capacity));
                int t = turn++ & 0x7fffffff;
                var best = all.Select((x, i) => new { x, i })
                    .OrderBy(p => (p.x.Active + 1) / (p.x.Capacity <= 0 ? 1 : Math.Max(0.25, p.x.Capacity / top)))
                    .ThenBy(p => (p.i + t) % all.Count).First().x;
                Interlocked.Increment(ref best.Active);
                return best;
            }
        }

        async Task<Tuple<TcpClient, Link>> Connect(string host, int port)
        {
            IPAddress[] found;
            try { found = await Dns.GetHostAddressesAsync(host).ConfigureAwait(false); }
            catch { return null; }
            if (found.Any(IPAddress.IsLoopback) && port == Port) return null;   // never to ourselves
            var v4 = found.FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork);
            if (v4 != null && (SpreadLocal || !Local(v4)))
            {
                var failed = new List<Link>();
                Link l;
                while ((l = Take(failed)) != null)
                {
                    var c = await Try(v4, port, l).ConfigureAwait(false);
                    if (c != null)
                    {
                        l.Fails = 0;
                        Interlocked.Increment(ref l.Connections);
                        // another link reached the site, so the failure belongs to the link and not to the site
                        foreach (var f in failed)
                        {
                            Interlocked.Increment(ref f.Failed);
                            if (++f.Fails >= 3) { f.BadUntil = DateTime.Now.AddSeconds(30); f.Fails = 0; }
                        }
                        return Tuple.Create(c, l);
                    }
                    Interlocked.Decrement(ref l.Active);
                    failed.Add(l);
                }
            }
            foreach (var a in found.OrderBy(a => a.AddressFamily == AddressFamily.InterNetwork ? 0 : 1).Take(3))
            {
                var c = await Try(a, port, null).ConfigureAwait(false);
                if (c != null) return Tuple.Create(c, (Link)null);
            }
            return null;
        }

        /// <summary>Opens a connection, through one adapter when a link is given.</summary>
        public static async Task<TcpClient> Try(IPAddress to, int port, Link link)
        {
            TcpClient c = null;
            try
            {
                c = new TcpClient(to.AddressFamily);
                c.NoDelay = true;
                if (link != null) Pin(c.Client, link);
                if (!await Within(c.ConnectAsync(to, port), 4000).ConfigureAwait(false)) { c.Close(); return null; }
                return c;
            }
            catch
            {
                if (c != null) c.Close();
                return null;
            }
        }

        public static void Pin(Socket s, Link link)
        {
            s.Bind(new IPEndPoint(link.Address, 0));
            // IP_UNICAST_IF (31): leave through this adapter whatever the route table prefers
            try { s.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)31, IPAddress.HostToNetworkOrder(link.Index)); }
            catch { }
        }
    }
}
