using System;
using System.Diagnostics;
using System.Drawing;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

internal sealed class JavDbLogin : Form
{
    private readonly string origin;
    private readonly string verifyPath;
    private readonly bool isJavBus;
    private readonly bool readMovie;
    private static readonly Color PanelColor = Color.FromArgb(37, 36, 42);
    private static readonly Color Foreground = Color.FromArgb(245, 243, 245);
    private static readonly Color Accent = Color.FromArgb(255, 139, 87);
    private readonly WebView2 browser = new WebView2 { Dock = DockStyle.Fill };
    private readonly Button finish = new Button { Text = "完成登录", AutoSize = true, Enabled = false };
    private readonly Label status = new Label { Text = "正在打开 JavDB…", AutoSize = true, Padding = new Padding(4, 8, 4, 0) };
    private bool verifying;
    private bool moviePageReady;
    private ulong verificationNavigation;
    private int result = 1;
    private int browserProcessId;

    [STAThread]
    private static int Main(string[] args)
    {
        if ((args.Length != 3 && args.Length != 4) || (args[1] != "system" && args[1] != "none") ||
            (args[2] != "JAVBUS" && args[2] != "JAVDB")) return 3;
        string movie = args.Length == 4 ? args[3] : null;
        if (movie != null && (args[2] != "JAVBUS" || !Regex.IsMatch(movie, @"\A[A-Z0-9]+(?:-[A-Z0-9]+)+\z") || movie.Length > 40)) return 3;
        try { CoreWebView2Environment.GetAvailableBrowserVersionString(); }
        catch (WebView2RuntimeNotFoundException) { return 2; }
        catch (Exception) { return 3; }

        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        using (var form = new JavDbLogin(args[0], args[1] == "none", args[2] == "JAVBUS", movie))
        {
            Application.Run(form);
            form.browser.Dispose();
            if (form.browserProcessId != 0)
            {
                try
                {
                    using (var process = Process.GetProcessById(form.browserProcessId)) process.WaitForExit(5000);
                }
                catch (ArgumentException) { }
            }
            return form.result;
        }
    }

    protected override bool ShowWithoutActivation { get { return readMovie; } }

    private JavDbLogin(string profile, bool direct, bool javBus, string movie)
    {
        isJavBus = javBus;
        readMovie = movie != null;
        origin = javBus ? "https://www.javbus.com" : "https://javdb.com";
        verifyPath = javBus ? "/" + (movie ?? "SSIS-001") : "/users/want_watch_videos";
        if (readMovie) { Opacity = 0; ShowInTaskbar = false; }
        Text = javBus ? "Pikex · 验证 JavBus" : "Pikex · 登录 JavDB";
        if (javBus) { finish.Text = "确认访问"; status.Text = "正在打开 JavBus…"; }
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(860, 680);
        MinimumSize = new Size(550, 440);
        BackColor = PanelColor;
        ForeColor = Foreground;
        browser.DefaultBackgroundColor = Color.FromArgb(25, 24, 29);
        var bar = new FlowLayoutPanel { Dock = DockStyle.Top, AutoSize = true, Padding = new Padding(12), BackColor = PanelColor };
        var cancel = new Button { Text = "取消", AutoSize = true };
        StyleButton(finish, Accent, PanelColor);
        StyleButton(cancel, Color.FromArgb(56, 54, 63), Foreground);
        bar.Controls.AddRange(new Control[] { finish, cancel, status });
        Controls.Add(browser);
        Controls.Add(bar);
        cancel.Click += (sender, args) => Close();
        finish.Click += async (sender, args) =>
        {
            verifying = true;
            finish.Enabled = false;
            status.Text = "正在验证会话…";
            if (isJavBus && moviePageReady) await ConfirmPage(200);
            else browser.CoreWebView2.Navigate(origin + verifyPath);
        };
        Shown += async (sender, args) =>
        {
            try
            {
                int dark = 1;
                DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));
                var options = new CoreWebView2EnvironmentOptions(direct ? "--no-proxy-server" : "");
                var environment = await CoreWebView2Environment.CreateAsync(null, profile, options);
                if (IsDisposed) return;
                await browser.EnsureCoreWebView2Async(environment);
                if (IsDisposed) return;
                var web = browser.CoreWebView2;
                browserProcessId = (int)web.BrowserProcessId;
                web.Profile.PreferredColorScheme = CoreWebView2PreferredColorScheme.Dark;
                await web.AddScriptToExecuteOnDocumentCreatedAsync(@"document.addEventListener('DOMContentLoaded', () => {
                    if (window.top !== window) return;
                    const theme = document.createElement('style');
                    theme.textContent = 'html{color-scheme:dark} body,.section,.container,.navbar,.navbar-menu,.panel,.panel-block,.card,.box,.modal-card-body{background-color:#19181d!important;color:#f5f3f5!important}'
                      + ' input,select,textarea,.button:not(.is-primary){background-color:#302e36!important;color:#f5f3f5!important;border-color:#5f5b69!important}'
                      + ' a,.label,.title,.subtitle,strong,.help{color:inherit} a:hover{color:#ff8b57!important}';
                    document.head.appendChild(theme);
                });");
                if (IsDisposed) return;
                web.Settings.IsPasswordAutosaveEnabled = false;
                web.Settings.IsGeneralAutofillEnabled = false;
                web.Settings.IsWebMessageEnabled = false;
                web.Settings.AreDevToolsEnabled = false;
                web.NavigationStarting += (view, navigation) =>
                {
                    moviePageReady = false;
                    navigation.Cancel = !IsJavDb(navigation.Uri);
                    if (verifying && navigation.Uri == origin + verifyPath) verificationNavigation = navigation.NavigationId;
                };
                web.NewWindowRequested += (view, navigation) => navigation.Handled = true;
                web.NavigationCompleted += Verify;
                verifying = readMovie;
                web.Navigate(origin + (isJavBus ? verifyPath : "/login"));
                finish.Enabled = true;
                status.Text = isJavBus ? "看到影片详情后点击「确认访问」。若出现年龄验证，请在网页完成。" : "在网页中登录，完成后点击「完成登录」。";
            }
            catch (WebView2RuntimeNotFoundException) { result = 2; Close(); }
            catch (Exception) { result = 3; Close(); }
        };
    }

    private static void StyleButton(Button button, Color background, Color foreground)
    {
        button.FlatStyle = FlatStyle.Flat;
        button.FlatAppearance.BorderSize = 0;
        button.BackColor = background;
        button.ForeColor = foreground;
        button.Padding = new Padding(12, 5, 12, 5);
        button.UseVisualStyleBackColor = false;
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);

    private async void Verify(object sender, CoreWebView2NavigationCompletedEventArgs args)
    {
        if (IsDisposed) return;
        var source = browser.CoreWebView2.Source;
        moviePageReady = args.IsSuccess && args.HttpStatusCode == 200 && IsJavDb(source) &&
            new Uri(source).AbsolutePath.TrimEnd('/').Equals(verifyPath, StringComparison.OrdinalIgnoreCase);
        if (verifying && args.NavigationId == verificationNavigation) await ConfirmPage(args.HttpStatusCode);
    }

    private async System.Threading.Tasks.Task ConfirmPage(int statusCode)
    {
        try
        {
            var web = browser.CoreWebView2;
            if (readMovie)
            {
                if (statusCode == 404) result = 4;
                else if (moviePageReady)
                {
                    var markup = await ReadMarkup(web);
                    if (!IsDisposed && markup != null)
                    {
                        WriteResult(markup);
                        result = 0;
                    }
                }
                Close();
                return;
            }
            if (moviePageReady)
            {
                var cookies = await web.CookieManager.GetCookiesAsync(origin + verifyPath);
                if (IsDisposed) return;
                if (isJavBus)
                {
                    var verified = cookies.Where(cookie =>
                        (cookie.Name == "age" || cookie.Name == "PHPSESSID" || cookie.Name == "dv") &&
                        !string.IsNullOrWhiteSpace(cookie.Value) &&
                        (cookie.Domain.TrimStart('.').Equals("www.javbus.com", StringComparison.OrdinalIgnoreCase) ||
                         cookie.Domain.TrimStart('.').Equals("javbus.com", StringComparison.OrdinalIgnoreCase)))
                        .GroupBy(cookie => cookie.Name).Select(group => group.First()).ToList();
                    var markup = await ReadMarkup(web);
                    if (IsDisposed) return;
                    if (markup != null)
                    {
                        WriteResult(string.Join("; ", verified.Select(cookie => cookie.Name + "=" + cookie.Value)) + "\n" + markup);
                        result = 0;
                        Close();
                        return;
                    }
                }
                var session = cookies.FirstOrDefault(cookie => !isJavBus && cookie.Name == "_jdb_session" &&
                    cookie.Domain.TrimStart('.').Equals("javdb.com", StringComparison.OrdinalIgnoreCase));
                if (session != null && !string.IsNullOrWhiteSpace(session.Value))
                {
                    Console.WriteLine(session.Value);
                    result = 0;
                    Close();
                    return;
                }
            }
            status.Text = isJavBus ? "JavBus 尚未打开影片详情，请检查网页。" : "会话尚未通过验证，请完成网页登录后重试。";
        }
        catch (Exception)
        {
            if (!IsDisposed)
            {
                if (readMovie) Close();
                else status.Text = "暂时无法验证会话，请重试。";
            }
        }
        finally
        {
            verifying = false;
            if (!IsDisposed) finish.Enabled = true;
        }
    }

    private static async System.Threading.Tasks.Task<string> ReadMarkup(CoreWebView2 web)
    {
        var snapshot = await web.ExecuteScriptWithResultAsync("document.documentElement.outerHTML");
        if (!snapshot.Succeeded) return null;
        string markup;
        int isString;
        snapshot.TryGetResultAsString(out markup, out isString);
        return isString != 0 && markup != null && Encoding.UTF8.GetByteCount(markup) <= 2000000 ? markup : null;
    }

    private static void WriteResult(string value)
    {
        var bytes = Encoding.UTF8.GetBytes(value);
        Console.OpenStandardOutput().Write(bytes, 0, bytes.Length);
    }

    private bool IsJavDb(string value)
    {
        Uri uri;
        return Uri.TryCreate(value, UriKind.Absolute, out uri) && uri.Scheme == "https" &&
            uri.Host.Equals(new Uri(origin).Host, StringComparison.OrdinalIgnoreCase) && uri.Port == 443 &&
            string.IsNullOrEmpty(uri.UserInfo);
    }
}
