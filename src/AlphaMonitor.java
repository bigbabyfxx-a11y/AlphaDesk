import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableRowSorter;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

public class AlphaMonitor extends JFrame {
    static final String VERSION = "v5.4.0";
    static final String URL = "https://www.binance.com/bapi/defi/v1/public/wallet-direct/buw/wallet/cex/alpha/all/token/list";
    static final int MAX_CUSTOM_CONTRACTS = 60;
    static final int MAX_TRACKED_ADDRESSES = 20;

    static final Color INK = new Color(34, 35, 37), MUTED = new Color(110, 113, 116), CANVAS = new Color(248, 249, 247),
        SIDEBAR = new Color(244, 245, 243), GREEN = new Color(16, 143, 110), RED_DANGER = new Color(196, 43, 56), LINE = new Color(229, 232, 229);
    static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
    static final String UI_FONT_NAME = resolveUiFontName();
    static final List<Image> APP_ICONS = createAppIcons();

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(12)).proxy(ProxySelector.getDefault()).build();
    final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "alpha-monitor"); t.setDaemon(true); return t; });
    final ScheduledExecutorService marketWorker = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "alpha-footer"); t.setDaemon(true); return t; });
    final ExecutorService riskWorker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "alpha-risk-scan"); t.setDaemon(true); return t; });
    final ScheduledExecutorService trackerWorker = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "alpha-address-tracker"); t.setDaemon(true); return t; });
    final ScheduledExecutorService anomalyWorker = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "alpha-position-anomaly"); t.setDaemon(true); return t; });
    final ScheduledExecutorService futuresWorker = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "alpha-futures-monitor"); t.setDaemon(true); return t; });
    final ScheduledExecutorService xPostWorker = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "alpha-x-publisher"); t.setDaemon(true); return t; });
    ScheduledFuture<?> task;
    ScheduledFuture<?> trackerTask;
    ScheduledFuture<?> anomalyTask;
    ScheduledFuture<?> futuresTask;
    ScheduledFuture<?> xPostTask;

    final Map<String, Deque<Sample>> history = new ConcurrentHashMap<>();
    final Map<String, Long> lastAlert = new ConcurrentHashMap<>();

    // Columns: 0排名, 1项目, 2价格, 3 1h涨跌, 4 24h涨跌, 5区间幅度, 6市值$, 7流通率, 8流动性$, 9成交额$, 10换手率, 11风险/增发, 12合约地址, 13完整地址(隐藏)
    final DefaultTableModel tokenModel = new DefaultTableModel(
        new String[]{"排名", "项目", "价格", "1h 涨跌", "24h 涨跌", "区间幅度", "市值 $", "流通率", "流动性 $", "成交额 $", "换手率", "风险/增发", "合约地址", "完整地址"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 || (c >= 2 && c <= 10) ? NumericCell.class : String.class; }
    };

    final DefaultTableModel alertModel = new DefaultTableModel(
        new String[]{"时间", "项目", "周期/类型", "幅度", "状态与核验", "价格", "合约地址"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
        @Override public Class<?> getColumnClass(int c) { return c == 3 || c == 5 ? NumericCell.class : String.class; }
    };

    final JTable tokens = new JTable(tokenModel), favoriteTokens = new JTable(tokenModel), alerts = new JTable(alertModel);

    // Tracker columns: 0时间, 1追踪地址, 2类型·路由, 3代币, 4数量, 5支付/收到, 6金额, 7交易哈希, 8代币合约(隐藏)
    final DefaultTableModel trackerModel = new DefaultTableModel(
        new String[]{"时间", "追踪地址", "类型 · 路由", "代币", "数量", "支付/收到", "金额", "交易哈希", "代币合约"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    final JTable trackerTable = new JTable(trackerModel);
    final DefaultListModel<String> trackedListModel = new DefaultListModel<>();
    final JList<String> trackedList = new JList<>(trackedListModel);
    final JTextField trackedInput = new JTextField(34);
    final JLabel trackerStatus = new JLabel("添加 BSC 地址后合并扫描（支持地址备注、原生 BNB、V4金库及多地址共振买入告警）。");
    final RpcAddressTracker rpcAddressTracker = new RpcAddressTracker();
    final Set<String> seenTrackedTrades = new HashSet<>();
    final Set<String> seenResonanceKeys = ConcurrentHashMap.newKeySet();
    final Map<String, String> addressLabels = new ConcurrentHashMap<>();
    boolean trackerBaselineReady;

    final JTextArea log = new JTextArea(5, 40);
    final JLabel status = new JLabel("尚未连接");
    final JSpinner interval = new JSpinner(new SpinnerNumberModel(30, 10, 3600, 10));
    final JTextField oneMin = new JTextField("99", 3), tenMin = new JTextField("", 3), thirtyMin = new JTextField("", 3), oneHour = new JTextField("", 3);
    final JTextField instantDrop = new JTextField("90", 3);
    final JTextField maxDropLimit = new JTextField("99.5", 4);
    final JTextField ampAlertThreshold = new JTextField("", 3);
    final JTextField pumpAlertThreshold = new JTextField("15", 3);
    final JComboBox<String> ampMode = new JComboBox<>(new String[]{"24h/实时振幅", "1h 采样振幅", "10m 采样振幅"});
    final JCheckBox sysNotify = new JCheckBox("系统横幅/提示音", true);

    final JSpinner liquidity = new JSpinner(new SpinnerNumberModel(100000, 0, 100000000, 10000));
    final JSpinner volume = new JSpinner(new SpinnerNumberModel(50000, 0, 100000000, 10000));
    final JButton start = new JButton("开始监控"), stop = new JButton("停止"), test = new JButton("测试刷新");

    final Path baseDir = Paths.get(System.getProperty("user.home"), "Documents", "BinanceAlphaBSC");
    final Path eventFile = baseDir.resolve("alerts.csv");
    final Path tradeFile = baseDir.resolve("trade-attempts.csv");
    final Path customFile = baseDir.resolve("custom-contracts.txt");
    final Path favoritesFile = baseDir.resolve("favorites.txt");
    final Path trackedFile = baseDir.resolve("tracked-addresses.txt");
    final Path addressLabelsFile = baseDir.resolve("address-labels.tsv");
    final Path watchWalletFile = baseDir.resolve("watch-wallet.txt");
    final Path detailData = baseDir.resolve("detail-data");

    final PositionAnomalyMonitor anomalyMonitor = new PositionAnomalyMonitor(baseDir);
    // Chip summary columns: 0项目, 1价格, 2持有人数, 3人数变化, 4币安Alpha仓%, 5站内净变化, 6外部大户前10%, 7外部变化, 8Dev创建者%, 9筹码与流向状态, 10核验时间, 11完整地址(隐藏)
    final DefaultTableModel chipModel = new DefaultTableModel(
        new String[]{"项目", "价格", "持有人数", "人数变化", "币安Alpha仓%", "站内净变化", "外部大户前10%", "外部变化", "Dev创建者%", "筹码与流向状态", "核验时间", "完整地址"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
        @Override public Class<?> getColumnClass(int c) { return (c >= 1 && c <= 8) ? NumericCell.class : String.class; }
    };
    final JTable chipTable = new JTable(chipModel);
    // Anomaly events columns: 0时间, 1项目, 2异动类型, 3变动幅度/金额, 4异动详情说明, 5关联地址/哈希, 6代币合约(隐藏)
    final DefaultTableModel anomalyModel = new DefaultTableModel(
        new String[]{"时间", "项目", "异动类型", "变动幅度/金额", "异动详情说明", "关联地址/哈希", "代币合约"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    final JTable anomalyTable = new JTable(anomalyModel);
    final JSpinner whalePctSpinner = new JSpinner(new SpinnerNumberModel(0.5, 0.1, 20.0, 0.1));
    final JSpinner whaleUsdSpinner = new JSpinner(new SpinnerNumberModel(10000.0, 500.0, 5000000.0, 2000.0));
    final JCheckBox autoLinkAnomalyBox = new JCheckBox("随市场监控自动巡检", true);
    final JTextField watchWalletInput = new JTextField(34);
    final JLabel anomalyStatus = new JLabel("就绪：自动巡检收藏/自选筹码结构、链上大单/分仓及只读守护钱包持仓变动（无需导入私钥）。");
    volatile String savedWatchWallet = "";

    // All-Chain Alpha × Binance USDT-M Perpetual Futures Monitor (v5.0.0)
    final AlphaFuturesMonitor futuresMonitor = new AlphaFuturesMonitor();
    final Map<String, AlphaFuturesMonitor.FuturesRow> futuresRowMap = new ConcurrentHashMap<>();
    final Set<String> alertedSweetFutures = ConcurrentHashMap.newKeySet();
    // Columns: 0标的/公链, 1合约价/24H, 2市值/合约量, 3量能异动, 4费率/OI 24H, 5 1h OI/多空比, 6异动信号标签, 7 ADL, 8上涨潜力分, 9合约代码(隐藏)
    final DefaultTableModel futuresModel = new DefaultTableModel(
        new String[]{"标的 / 公链", "最新价 / 24H", "市值 / 24H合约量", "量能异动", "费率 / OI 24H", "1h OI / 多空结构", "异动信号标签", "ADL", "上涨潜力分", "合约代码"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
        @Override public Class<?> getColumnClass(int c) {
            return (c >= 1 && c <= 5) || c == 8 ? NumericCell.class : String.class;
        }
    };
    final JTable futuresTable = new JTable(futuresModel);
    TableRowSorter<DefaultTableModel> futuresSorter;
    final JComboBox<String> futuresChainFilter = new JComboBox<>(new String[]{
        "全部公链", "BSC", "Ethereum", "Solana", "Base", "Arbitrum", "Sui", "其他公链"
    });
    final JComboBox<String> futuresStageFilter = new JComboBox<>(new String[]{
        "全部信号", "● [甜区] 起爆甜区", "极负费率轧空 (≤-0.1%)", "1h OI 突增 (≥+8%)", "大户多·散户空背离", "★ 纯Alpha(无主站现货)", "● [警戒] 追高/画门"
    });
    final JTextField futuresSearchField = new JTextField(11);
    final JLabel futuresCountBadge = new JLabel("全链 0 条");
    final JLabel futuresStatus = new JLabel("点击「立即刷新全链排行」或开启自动监控，实时扫描全链（ETH/SOL/BSC/Base/Arb/Sui）已上币安永续合约的 Alpha 项目。");
    volatile long lastFuturesRefreshAtMs = 0L;

    // Customizable Alert Rules & Apple iOS Bark Push (v5.4.0)
    final Path alertRulesFile = baseDir.resolve("alert-rules.properties");
    final MobilePushNotifier mobilePush = new MobilePushNotifier();
    volatile MobilePushNotifier.FuturesAlertRules futuresAlertRules = MobilePushNotifier.FuturesAlertRules.defaults();
    volatile String savedBarkEndpoint = "";
    final JLabel futuresAlertBadge = new JLabel("提醒：甜区≥80分");

    // 1-Hour Summary & X (Twitter) Smart Auto-Publisher (v5.2.0)
    record TimedAnomaly(long atMs, PositionAnomalyMonitor.AnomalyEvent event) {}
    final TwitterPublisher twitterPublisher = new TwitterPublisher();
    final HourlyTweetComposer tweetComposer = new HourlyTweetComposer();
    final Deque<TimedAnomaly> recentAnomaliesWindow = new ConcurrentLinkedDeque<>();
    final Path xHistoryFile = baseDir.resolve("x-posts.csv");
    final Path xCardsDir = baseDir.resolve("x-cards");
    volatile TwitterPublisher.XCredentials savedXCreds;
    volatile HourlyTweetComposer.ComposedDraft currentXDraft;
    final JSpinner xMinScoreSpinner = new JSpinner(new SpinnerNumberModel(75, 50, 95, 1));
    final JSpinner xIntervalMinSpinner = new JSpinner(new SpinnerNumberModel(60, 15, 720, 15));
    final JComboBox<String> xStyleCombo = new JComboBox<>(new String[]{
        "中文精炼版 (≤280权重·适配免费号)",
        "English Quant Brief (≤280 chars)",
        "X 蓝标深度长研报 (不限字数)"
    });
    final JCheckBox xAlignHourBox = new JCheckBox("对齐整点触发", true);
    final JCheckBox xSkipCalmBox = new JCheckBox("平淡行情自动跳过(防刷屏)", true);
    final JCheckBox xAttachCardBox = new JCheckBox("附带 1200×675 深色配图", true);
    final JCheckBox xSemiAutoPopupBox = new JCheckBox("无API时到点自动拉起浏览器", false);
    final JTextArea xDraftArea = new JTextArea(8, 36);
    final JLabel xWeightLabel = new JLabel("X 权重字数：0 / 280");
    final JLabel xCredStatusLabel = new JLabel("未配置 API（可使用半自动浏览器模式）");
    final JLabel xPostStatus = new JLabel("就绪：支持官方 X API v2 无人值守定时发推（含高清深色配图），或免 API 一键复制配图拉起已登录浏览器发布。");
    final CardPreviewPanel xCardPreview = new CardPreviewPanel();
    final DefaultTableModel xHistoryModel = new DefaultTableModel(
        new String[]{"时间", "模式", "主推标的", "发布结果（双击打开推文）", "链接URL"}, 0
    ) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    final JTable xHistoryTable = new JTable(xHistoryModel);

    final JPasswordField rpc = new JPasswordField(28);
    final JSpinner buyAmount = new JSpinner(new SpinnerNumberModel(10.0, 1.0, 10000.0, 1.0));
    final JSpinner dayLimit = new JSpinner(new SpinnerNumberModel(50.0, 1.0, 100000.0, 10.0));
    final JSpinner slippage = new JSpinner(new SpinnerNumberModel(1.0, 0.1, 2.0, 0.1));
    final JSpinner maxTaxSpinner = new JSpinner(new SpinnerNumberModel(5.0, 0.0, 50.0, 0.5));
    final JCheckBox blockMintableBox = new JCheckBox("拦截可增发/蜜罐高危合约", true);
    final JCheckBox live = new JCheckBox("启用真实自动买入");
    final JLabel walletState = new JLabel("钱包未连接");
    final JLabel quotaLabel = new JLabel("今日已用额度：$0.00 / $50.00");
    final JLabel btcLabel = new JLabel("BTC  —"), ethLabel = new JLabel("ETH  —"), solLabel = new JLabel("SOL  —");
    final JLabel bnbLabel = new JLabel("BNB  未连接"), usdtLabel = new JLabel("USDT  未连接");

    final CardLayout pageLayout = new CardLayout();
    final JPanel pages = new JPanel(pageLayout);
    final List<JButton> navButtons = new ArrayList<>();
    final Map<String, DetailFrame> detailWindows = new ConcurrentHashMap<>();
    final Map<String, Long> traded = new ConcurrentHashMap<>();
    final Set<String> inFlightBuys = ConcurrentHashMap.newKeySet();
    final Map<String, PendingSwap> pendingSwaps = new ConcurrentHashMap<>();
    final Map<String, Map<?, ?>> lastTokens = new ConcurrentHashMap<>();
    final Set<String> customContracts = ConcurrentHashMap.newKeySet();
    final Set<String> favorites = ConcurrentHashMap.newKeySet();
    final Set<String> trackedAddresses = ConcurrentHashMap.newKeySet();
    TableRowSorter<DefaultTableModel> favoriteSorter;

    final Map<String, String> mintStatuses = new ConcurrentHashMap<>();
    final Map<String, Long> mintChecked = new ConcurrentHashMap<>();
    final Map<String, Double> displayedPrices = new HashMap<>();
    final Map<String, PriceMotion> priceMotions = new HashMap<>();
    final Map<String, LimitOrder> limitOrders = new ConcurrentHashMap<>();
    final Map<String, PriceChannel> priceChannels = new ConcurrentHashMap<>();

    volatile String holderApiKey = "";
    volatile String savedRpc = "";
    final javax.swing.Timer priceTimer = new javax.swing.Timer(25, e -> {
        priceMotions.entrySet().removeIf(item -> System.nanoTime() - item.getValue().started() > 450_000_000L);
        tokens.repaint();
        if (priceMotions.isEmpty()) ((javax.swing.Timer) e.getSource()).stop();
    });

    volatile ChainTrader trader;
    volatile TrayIcon trayIcon;
    volatile boolean autoBuyEnabled;
    volatile long walletGeneration;
    volatile long tradeGeneration;
    volatile double spentToday;
    volatile Settings active;

    record Sample(long time, double price, double liquidity, double holders) {}
    record Settings(int interval, double[] drops, double instantDrop, double maxDrop, double ampAlert, double pumpAlert, double liquidity, double volume) {}
    record NumericCell(double raw, String display) { @Override public String toString() { return display; } }
    record PriceMotion(String from, String to, long started, int direction) {}
    record LimitOrder(String side, BigDecimal amount, double target, String wallet) {}
    record PriceChannel(Double lower, Double upper) {}
    record PendingSwap(String address, String symbol, int decimals, double usdtSpent, String swapHash, String approveHash, boolean refundOnRevert, long createdAtMs) {}

    static TableRowSorter<DefaultTableModel> numericSorter(DefaultTableModel model, int... columns) {
        TableRowSorter<DefaultTableModel> sorter = new TableRowSorter<>(model);
        for (int column : columns) {
            sorter.setComparator(column, (a, b) -> {
                NumericCell left = (NumericCell) a, right = (NumericCell) b;
                boolean leftMissing = !Double.isFinite(left.raw()), rightMissing = !Double.isFinite(right.raw());
                if (leftMissing || rightMissing) {
                    if (leftMissing == rightMissing) return 0;
                    int result = leftMissing ? 1 : -1;
                    for (RowSorter.SortKey key : sorter.getSortKeys()) {
                        if (key.getColumn() == column) {
                            if (key.getSortOrder() == SortOrder.DESCENDING) result = -result;
                            break;
                        }
                    }
                    return result;
                }
                return Double.compare(left.raw(), right.raw());
            });
        }
        return sorter;
    }

    static final int[] WINDOWS = {60, 600, 1800, 3600};
    static final String[] WINDOW_NAMES = {"1min", "10min", "30min", "1h"};

    @SuppressWarnings("unchecked")
    AlphaMonitor() {
        super("Alpha Desk · 全链合约 & BSC " + VERSION);
        setIconImages(APP_ICONS);
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                ChainTrader old = trader;
                trader = null;
                if (old != null) old.close();
                TrayIcon ti = trayIcon;
                trayIcon = null;
                if (ti != null && SystemTray.isSupported()) {
                    try { SystemTray.getSystemTray().remove(ti); } catch (Exception ignored) {}
                }
                rpcAddressTracker.close();
                anomalyMonitor.close();
                futuresMonitor.close();
                worker.shutdownNow();
                marketWorker.shutdownNow();
                riskWorker.shutdownNow();
                trackerWorker.shutdownNow();
                anomalyWorker.shutdownNow();
                futuresWorker.shutdownNow();
                xPostWorker.shutdownNow();
            }
        });
        setSize(1580, 940);
        setLocationRelativeTo(null);
        futuresAlertRules = MobilePushNotifier.loadRules(alertRulesFile);
        buildDashboard();
        updateFuturesAlertBadge();
        append("客户端 " + VERSION + " 已就绪（支持 macOS / Windows 双平台 · 自定义异动提醒 + iPhone Bark 推送 + 手机全屏看板 · 本机凭据采用 " + WalletVault.storageDisplayName() + "）。真实交易保持关闭。");
        if (Files.exists(WalletVault.LEGACY_FILE)) append("检测到旧版 wallet.vault 文件；当前版本使用 " + WalletVault.storageDisplayName() + "，旧文件保持不动。");
        loadTradeLedger();
        updateQuotaLabel();
        loadCustomContracts();
        loadAddressLabels();
        loadAddressSets();
        loadWatchWallet();
        loadXPostHistory();
        restoreBarkEndpoint();
        restoreXCredentials();
        restoreApiKey();
        restoreConnection();
    }

    @SuppressWarnings("unchecked")
    void buildDashboard() {
        getContentPane().setBackground(CANVAS);
        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        controls.setOpaque(false);
        addField(controls, "采样秒", interval);
        addField(controls, "1m跌%", oneMin);
        addField(controls, "10m跌%", tenMin);
        addField(controls, "30m跌%", thirtyMin);
        addField(controls, "1h跌%", oneHour);
        addField(controls, "瞬时跌%", instantDrop);
        addField(controls, "最大跌%", maxDropLimit);
        maxDropLimit.setToolTipText("跌幅区间上限（防撤池归零）：超出此跌幅视为归零/异常断流并拦截自动买入，留空则不设上限");
        addField(controls, "放量拉升%", pumpAlertThreshold);
        pumpAlertThreshold.setToolTipText("右侧主升浪预警：10分钟内涨幅达到此值且换手率≥1.0x时发出放量拉升告警（仅预警不触发暴跌抄底），留空关闭");
        addField(controls, "振幅告警%", ampAlertThreshold);
        ampAlertThreshold.setToolTipText("采样窗口内 (最高-最低)/最低 达到此百分比时发出区间振幅告警，留空关闭");
        addField(controls, "列表振幅", ampMode);
        ampMode.addActionListener(e -> refreshAmplitudeColumn());

        JPanel controls2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 9, 4));
        controls2.setOpaque(false);
        addField(controls2, "最低流动性 $", liquidity);
        addField(controls2, "最低成交额 $", volume);
        sysNotify.setOpaque(false);
        controls2.add(sysNotify);

        JButton openDetail = new JButton("查看详情"), addContract = new JButton("添加合约"),
            importContracts = new JButton("批量导入"), removeContract = new JButton("删除自选"),
            favorite = new JButton("☆ 收藏/取消"), haltBtn = new JButton("■ 紧急停止交易");
        controls2.add(test);
        controls2.add(start);
        controls2.add(stop);
        controls2.add(addContract);
        controls2.add(importContracts);
        controls2.add(removeContract);
        controls2.add(favorite);
        controls2.add(openDetail);
        controls2.add(haltBtn);
        stop.setEnabled(false);

        styleButton(test, false);
        styleButton(start, true);
        styleButton(stop, false);
        styleButton(addContract, false);
        styleButton(importContracts, false);
        styleButton(removeContract, false);
        styleButton(favorite, false);
        styleButton(openDetail, false);
        styleDangerButton(haltBtn);

        openDetail.addActionListener(e -> openSelectedDetail());
        addContract.addActionListener(e -> addCustomContract());
        importContracts.addActionListener(e -> importCustomContracts());
        removeContract.addActionListener(e -> removeCustomContract());
        favorite.addActionListener(e -> toggleFavorite(tokens));
        haltBtn.addActionListener(e -> emergencyStop());

        JPanel controlsCard = card(new BorderLayout());
        JPanel controlsRows = new JPanel();
        controlsRows.setOpaque(false);
        controlsRows.setLayout(new BoxLayout(controlsRows, BoxLayout.Y_AXIS));
        controlsRows.add(controls);
        controlsRows.add(controls2);
        controlsCard.add(controlsRows);

        configureTokenTable(tokens);
        configureTokenTable(favoriteTokens);
        favoriteSorter = (TableRowSorter<DefaultTableModel>) favoriteTokens.getRowSorter();
        refreshFavoriteFilter();

        alerts.setRowSorter(numericSorter(alertModel, 3, 5));
        styleTable(alerts);
        alerts.setFillsViewportHeight(true);

        JScrollPane list = new JScrollPane(tokens);
        list.setBorder(null);
        list.getViewport().setBackground(Color.WHITE);
        JPanel listCard = card(new BorderLayout());
        listCard.add(list, BorderLayout.CENTER);
        JLabel note = muted("跌幅区间：[跌幅门槛% ~ 最大跌幅%]（过滤撤池归零与流动性骤降 >70%）；候选暴跌自动交叉核验 DEX Screener 最深池与 GoPlus 税率/蜜罐风控。");
        JPanel monitorPage = page("市场监控", "Binance Alpha + 自选 BSC 合约 · 支持区间幅度监控与链上风控核验", controlsCard, listCard, note);

        JPanel favoriteControls = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        favoriteControls.setOpaque(false);
        JButton removeFavorite = new JButton("取消收藏"), favoriteDetail = new JButton("查看项目详情");
        styleButton(removeFavorite, false);
        styleButton(favoriteDetail, false);
        removeFavorite.addActionListener(e -> toggleFavorite(favoriteTokens));
        favoriteDetail.addActionListener(e -> openSelectedDetail(favoriteTokens));
        favoriteControls.add(removeFavorite);
        favoriteControls.add(favoriteDetail);
        JPanel favoriteCard = card(new BorderLayout());
        favoriteCard.add(new JScrollPane(favoriteTokens), BorderLayout.CENTER);
        JPanel favoritesPage = page("我的收藏", "只显示已收藏的 Alpha 与自选 BSC 项目", favoriteControls, favoriteCard);

        JPanel futuresPage = buildFuturesPage();
        JPanel xPostPage = buildXPostPage();
        JPanel trackerPage = buildTrackerPage();
        JPanel anomalyPage = buildAnomalyPage();

        JScrollPane alertsScroll = new JScrollPane(alerts);
        alertsScroll.setBorder(null);
        alertsScroll.getViewport().setBackground(Color.WHITE);
        JPanel alertCard = card(new BorderLayout());
        alertCard.add(alertsScroll);
        JPanel alertsPage = page("异动与跌幅告警", "符合合约起爆甜区、跌幅区间、区间振幅、持有人数骤变或价格通道阈值的项目记录在此", alertCard);

        JPanel walletCard = card(new BorderLayout());
        walletCard.add(tradePanel());
        JPanel walletPage = page("交易与钱包", "BSC 主网 · USDT · PancakeSwap V2/V3 · 回执结算与税率/蜜罐拦截", walletCard);

        log.setEditable(false);
        log.setLineWrap(true);
        log.setBackground(Color.WHITE);
        log.setForeground(INK);
        log.setFont(new Font("SansSerif", Font.PLAIN, 13));
        JPanel logCard = card(new BorderLayout());
        logCard.add(new JScrollPane(log));
        JPanel logPage = page("运行记录", "连接、全链合约异动、区间监控、筹码异动、风控核验和链上回执结算日志", logCard);

        pages.setOpaque(false);
        pages.add(monitorPage, "monitor");
        pages.add(futuresPage, "futures");
        pages.add(xPostPage, "xpost");
        pages.add(favoritesPage, "favorites");
        pages.add(trackerPage, "tracker");
        pages.add(anomalyPage, "anomaly");
        pages.add(alertsPage, "alerts");
        pages.add(walletPage, "wallet");
        pages.add(logPage, "log");

        JPanel sidebar = new JPanel();
        sidebar.setBackground(SIDEBAR);
        sidebar.setPreferredSize(new Dimension(210, 0));
        sidebar.setBorder(new EmptyBorder(30, 16, 16, 16));
        sidebar.setLayout(new BoxLayout(sidebar, BoxLayout.Y_AXIS));
        JLabel brand = new JLabel("◈  Alpha Desk");
        brand.setFont(new Font("SansSerif", Font.BOLD, 21));
        brand.setForeground(INK);
        brand.setAlignmentX(Component.LEFT_ALIGNMENT);
        sidebar.add(brand);
        sidebar.add(Box.createVerticalStrut(24));
        sidebar.add(navButton("市场监控 (BSC)", "monitor"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("全链合约异动", "futures"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("1h总结 · 发推", "xpost"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("我的收藏", "favorites"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("地址追踪", "tracker"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("持仓异动", "anomaly"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("异动与跌幅告警", "alerts"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("交易与钱包", "wallet"));
        sidebar.add(Box.createVerticalStrut(7));
        sidebar.add(navButton("运行记录", "log"));
        sidebar.add(Box.createVerticalGlue());

        JButton sideEmergency = new JButton("■ 紧急停止全部交易");
        styleDangerButton(sideEmergency);
        sideEmergency.setAlignmentX(Component.LEFT_ALIGNMENT);
        sideEmergency.setMaximumSize(new Dimension(176, 38));
        sideEmergency.addActionListener(e -> emergencyStop());
        sidebar.add(sideEmergency);
        sidebar.add(Box.createVerticalStrut(12));

        JLabel sideNote = muted("全链合约 + BSC  ·  " + VERSION);
        sideNote.setAlignmentX(Component.LEFT_ALIGNMENT);
        sidebar.add(sideNote);

        add(sidebar, BorderLayout.WEST);
        add(pages, BorderLayout.CENTER);
        add(footer(), BorderLayout.SOUTH);

        test.addActionListener(e -> worker.submit(this::poll));
        start.addActionListener(e -> startMonitoring());
        stop.addActionListener(e -> stopMonitoring());
        dayLimit.addChangeListener(e -> updateQuotaLabel());
        marketWorker.scheduleWithFixedDelay(this::refreshFooter, 0, 45, TimeUnit.SECONDS);
    }

    void emergencyStop() {
        tradeGeneration++;
        autoBuyEnabled = false;
        int cancelledLimits = limitOrders.size();
        limitOrders.clear();
        SwingUtilities.invokeLater(() -> {
            live.setSelected(false);
            status.setText("  已紧急停止自动交易 · " + LocalTime.now().format(CLOCK));
        });
        String msg = "【紧急停止】已立即关闭真实自动买入，并清空 " + cancelledLimits + " 个本地挂起限价单；监控仍可只读观测。";
        append(msg);
        notifySystem("Alpha Desk 紧急停止", "自动买入与本地限价单已全部熔断关闭。");
    }

    JPanel buildFuturesPage() {
        JPanel topBar = new JPanel();
        topBar.setOpaque(false);
        topBar.setLayout(new BoxLayout(topBar, BoxLayout.Y_AXIS));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 3));
        row1.setOpaque(false);
        futuresCountBadge.setOpaque(true);
        futuresCountBadge.setBackground(new Color(235, 242, 239));
        futuresCountBadge.setForeground(INK);
        futuresCountBadge.setFont(new Font("SansSerif", Font.BOLD, 12));
        futuresCountBadge.setBorder(new EmptyBorder(4, 10, 4, 10));

        JLabel legend = new JLabel("<html>&nbsp;&nbsp;<font color='#108f6e'>●</font> 起爆甜区&nbsp;&nbsp;&nbsp;<font color='#da9212'>●</font> 强异动&nbsp;&nbsp;&nbsp;<font color='#c42b38'>●</font> 追高/画门警戒&nbsp;&nbsp;&nbsp;<font color='#7e44c0'>●</font> 空头砸盘</html>");
        legend.setFont(new Font("SansSerif", Font.BOLD, 12));
        legend.setForeground(MUTED);

        JButton refreshBtn = new JButton("立即刷新全链排行");
        JButton autoBtn = new JButton("自动监控 (60s)");
        JButton stopFutBtn = new JButton("停止");
        JButton detailCardBtn = new JButton("合约×链上作战卡");
        JButton openBnbFutBtn = new JButton("打开币安合约页");
        JButton alertCfgBtn = new JButton("🔔 自定义提醒 / 手机Bark推送");
        JButton mobileWebBtn = new JButton("📱 手机全屏看板");
        styleButton(refreshBtn, false);
        styleButton(autoBtn, true);
        styleButton(stopFutBtn, false);
        styleButton(detailCardBtn, false);
        styleButton(openBnbFutBtn, false);
        styleButton(alertCfgBtn, false);
        styleButton(mobileWebBtn, false);

        futuresAlertBadge.setOpaque(true);
        futuresAlertBadge.setBackground(new Color(231, 246, 240));
        futuresAlertBadge.setForeground(new Color(11, 112, 83));
        futuresAlertBadge.setFont(new Font(UI_FONT_NAME, Font.BOLD, 12));
        futuresAlertBadge.setBorder(new EmptyBorder(4, 9, 4, 9));

        row1.add(futuresCountBadge);
        row1.add(refreshBtn);
        row1.add(autoBtn);
        row1.add(stopFutBtn);
        row1.add(detailCardBtn);
        row1.add(openBnbFutBtn);
        row1.add(alertCfgBtn);
        row1.add(mobileWebBtn);
        row1.add(legend);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 9, 3));
        row2.setOpaque(false);
        addField(row2, "公链筛选", futuresChainFilter);
        addField(row2, "信号与阶段", futuresStageFilter);
        addField(row2, "搜索标的/合约", futuresSearchField);
        JButton resetFilterBtn = new JButton("重置筛选");
        styleButton(resetFilterBtn, false);
        row2.add(resetFilterBtn);
        row2.add(futuresAlertBadge);
        row2.add(muted("提示：点击表头可按潜力分、量比、负费率排序；双击任意行打开全景作战卡"));

        topBar.add(row1);
        topBar.add(row2);

        futuresChainFilter.addActionListener(e -> applyFuturesFilter());
        futuresStageFilter.addActionListener(e -> applyFuturesFilter());
        futuresSearchField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { applyFuturesFilter(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { applyFuturesFilter(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { applyFuturesFilter(); }
        });
        resetFilterBtn.addActionListener(e -> {
            futuresChainFilter.setSelectedIndex(0);
            futuresStageFilter.setSelectedIndex(0);
            futuresSearchField.setText("");
            applyFuturesFilter();
        });

        refreshBtn.addActionListener(e -> futuresWorker.submit(() -> runFuturesRefresh(true)));
        autoBtn.addActionListener(e -> startFuturesMonitoring());
        stopFutBtn.addActionListener(e -> stopFuturesMonitoring());
        detailCardBtn.addActionListener(e -> openSelectedFuturesCard());
        openBnbFutBtn.addActionListener(e -> openSelectedBinanceFuturesWeb());
        alertCfgBtn.addActionListener(e -> openFuturesAlertConfigDialog());
        mobileWebBtn.addActionListener(e -> openMobileBoardGuideDialog());

        // Configure Futures Ranking Table
        futuresSorter = numericSorter(futuresModel, 1, 2, 3, 4, 5, 8);
        futuresTable.setRowSorter(futuresSorter);
        futuresTable.getColumnModel().removeColumn(futuresTable.getColumnModel().getColumn(9));
        styleTable(futuresTable);
        futuresTable.setRowHeight(58);
        futuresTable.setIntercellSpacing(new Dimension(0, 1));
        futuresTable.setShowHorizontalLines(true);
        futuresTable.setGridColor(new Color(238, 241, 239));

        int[] widths = {175, 118, 132, 92, 132, 148, 295, 62, 132};
        for (int i = 0; i < widths.length; i++) {
            futuresTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        futuresTable.getRowSorter().setSortKeys(List.of(new RowSorter.SortKey(8, SortOrder.DESCENDING)));
        futuresTable.setFillsViewportHeight(true);

        FuturesCellCanvas cellRenderer = new FuturesCellCanvas();
        for (int i = 0; i < futuresTable.getColumnCount(); i++) {
            futuresTable.getColumnModel().getColumn(i).setCellRenderer(cellRenderer);
        }
        futuresTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2 && futuresTable.getSelectedRow() >= 0) {
                    openSelectedFuturesCard();
                }
            }
        });

        JScrollPane scroll = new JScrollPane(futuresTable);
        scroll.setBorder(null);
        scroll.getViewport().setBackground(Color.WHITE);

        JPanel mainCard = card(new BorderLayout(0, 10));
        mainCard.add(topBar, BorderLayout.NORTH);
        mainCard.add(scroll, BorderLayout.CENTER);
        mainCard.add(futuresStatus, BorderLayout.SOUTH);

        return page(
            "币安 Alpha 全链合约异动监控排行",
            "全链覆盖 (ETH · Solana · BSC · Base · Arbitrum · Sui) × 币安 U本位永续合约 · 7日量比 / 1h&24h OI突增 / 极负费率轧空 / 大户散户多空背离 / 防画门评分",
            mainCard
        );
    }

    void applyFuturesFilter() {
        if (futuresSorter == null) return;
        String chainSel = str(futuresChainFilter.getSelectedItem());
        String stageSel = str(futuresStageFilter.getSelectedItem());
        String kw = futuresSearchField.getText().trim().toLowerCase(Locale.ROOT);

        futuresSorter.setRowFilter(new RowFilter<>() {
            @Override
            public boolean include(Entry<? extends DefaultTableModel, ? extends Integer> entry) {
                String perpSym = str(entry.getValue(9));
                AlphaFuturesMonitor.FuturesRow r = futuresRowMap.get(perpSym);
                if (r == null) return true;

                if (!"全部公链".equals(chainSel)) {
                    if ("其他公链".equals(chainSel)) {
                        if (Set.of("BSC", "Ethereum", "Solana", "Base", "Arbitrum", "Sui").contains(r.chainName())) return false;
                    } else if (!chainSel.equalsIgnoreCase(r.chainName())) {
                        return false;
                    }
                }

                if (stageSel.contains("[甜区]")) {
                    if (!"SWEET".equals(r.stage())) return false;
                } else if (stageSel.startsWith("极负费率")) {
                    if (!(r.fundingRatePercent() <= -0.10)) return false;
                } else if (stageSel.startsWith("1h OI")) {
                    if (!(Double.isFinite(r.oiChange1hPercent()) && r.oiChange1hPercent() >= 8.0)) return false;
                } else if (stageSel.startsWith("大户多")) {
                    if (!(Double.isFinite(r.topTraderLsRatio()) && Double.isFinite(r.retailLsRatio())
                        && r.topTraderLsRatio() >= 1.30 && r.retailLsRatio() <= 0.78)) return false;
                } else if (stageSel.startsWith("★")) {
                    if (r.listedBinanceSpot()) return false;
                } else if (stageSel.contains("[警戒]")) {
                    if (!"TRAP".equals(r.stage())) return false;
                }

                if (!kw.isEmpty()) {
                    String hay = (r.alphaSymbol() + " " + r.alphaName() + " " + r.perpSymbol() + " "
                        + r.chainName() + " " + r.contractAddress() + " " + r.quadrantLabel()).toLowerCase(Locale.ROOT);
                    if (!hay.contains(kw)) return false;
                }
                return true;
            }
        });
    }

    void startFuturesMonitoring() {
        if (futuresTask != null && !futuresTask.isCancelled()) return;
        futuresTask = futuresWorker.scheduleWithFixedDelay(() -> runFuturesRefresh(false), 0, 60, TimeUnit.SECONDS);
        futuresStatus.setText("全链合约异动自动监控已开启（每 60 秒更新全链 Alpha 永续合约量比、费率、OI 与大户多空比）。");
        append("全链 Alpha 合约异动自动监控已开启（60s 周期）。");
    }

    void stopFuturesMonitoring() {
        if (futuresTask != null) futuresTask.cancel(false);
        futuresTask = null;
        futuresStatus.setText("全链合约自动监控已停止。");
    }

    void runFuturesRefresh(boolean manual) {
        SwingUtilities.invokeLater(() -> futuresStatus.setText("正在并行拉取全链 Alpha 名单与币安 U本位永续合约行情、费率周期及 7日量比/OI/多空持仓数据…"));
        try {
            List<AlphaFuturesMonitor.FuturesRow> rows = futuresMonitor.refreshAll(anomalyMonitor, phaseRows ->
                SwingUtilities.invokeLater(() -> populateFuturesTable(phaseRows))
            );
            lastFuturesRefreshAtMs = System.currentTimeMillis();
            long sweetCount = rows.stream().filter(r -> "SWEET".equals(r.stage())).count();
            long squeezeCount = rows.stream().filter(r -> r.fundingRatePercent() <= -0.10).count();
            long deepCount = rows.stream().filter(AlphaFuturesMonitor.FuturesRow::deepLoaded).count();

            // Evaluate user-customizable Futures Alert Rules + Apple iOS Bark Push (v5.4.0)
            MobilePushNotifier.FuturesAlertRules curRules = futuresAlertRules;
            if (curRules.enabled()) {
                long evalNow = System.currentTimeMillis();
                int pushedThisCycle = 0;
                String barkUrl = savedBarkEndpoint;
                for (AlphaFuturesMonitor.FuturesRow r : rows) {
                    MobilePushNotifier.AlertDecision dec = mobilePush.evaluateFuturesRow(r, curRules, evalNow);
                    if (dec.shouldAlert()) {
                        String nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                        String summary = String.format(Locale.ROOT, "[%s] 潜力分 %d · 费率 %+.3f%%(%dh) · 7日量比 %s · 1h OI %s · %s",
                            r.chainName(), r.potentialScore(), r.fundingRatePercent(), r.fundingIntervalHours(),
                            Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.1fx", r.volumeRatio7d()) : "—",
                            Double.isFinite(r.oiChange1hPercent()) ? String.format(Locale.ROOT, "%+.1f%%", r.oiChange1hPercent()) : "—",
                            r.quadrantLabel());
                        SwingUtilities.invokeLater(() -> alertModel.insertRow(0, new Object[]{
                            nowStr,
                            r.alphaSymbol() + " (" + r.perpSymbol() + ")",
                            dec.triggerReason(),
                            new NumericCell(r.change24hPercent(), percentText(r.change24hPercent())),
                            summary,
                            new NumericCell(r.markPrice(), "$" + futuresPriceText(r.markPrice())),
                            r.contractAddress().isEmpty() ? r.perpSymbol() : r.contractAddress()
                        }));
                        append("【" + dec.triggerReason() + "】" + r.alphaSymbol() + " [" + r.chainName() + "] · " + summary);
                        if (pushedThisCycle < 3) {
                            pushedThisCycle++;
                            if (!manual) {
                                notifySystem(dec.triggerReason() + " · $" + r.alphaSymbol(), summary);
                            }
                            if (!barkUrl.isEmpty()) {
                                xPostWorker.submit(() -> {
                                    try {
                                        mobilePush.sendFuturesBarkAlert(barkUrl, r, dec.triggerReason(), curRules);
                                    } catch (Exception pushEx) {
                                        append("【Bark 推送异常】$" + r.alphaSymbol() + "：" + pushEx.getMessage());
                                    }
                                });
                            }
                        }
                    }
                }
            }

            String doneMsg = String.format(Locale.ROOT,
                "全链同步完成：共匹配 %d 个 Alpha 永续合约（已深度穿透 %d 个） · 起爆甜区 %d 个 · 极负费率逼空 %d 个 · 更新于 %s",
                rows.size(), deepCount, sweetCount, squeezeCount, LocalTime.now().format(CLOCK));
            SwingUtilities.invokeLater(() -> futuresStatus.setText(doneMsg));
        } catch (Exception ex) {
            String err = "全链合约行情拉取失败：" + ex.getMessage() + "（请检查网络或代理连接是否可访问币安合约公开接口）";
            SwingUtilities.invokeLater(() -> futuresStatus.setText(err));
            append(err);
        }
    }

    void updateFuturesAlertBadge() {
        boolean hasBark = savedBarkEndpoint != null && !savedBarkEndpoint.isEmpty();
        MobilePushNotifier.FuturesAlertRules r = futuresAlertRules;
        futuresAlertBadge.setText("🔔 " + r.summaryBadge(hasBark));
        if (!r.enabled()) {
            futuresAlertBadge.setBackground(new Color(238, 241, 240));
            futuresAlertBadge.setForeground(MUTED);
        } else if (hasBark) {
            futuresAlertBadge.setBackground(new Color(226, 247, 238));
            futuresAlertBadge.setForeground(new Color(11, 112, 83));
        } else {
            futuresAlertBadge.setBackground(new Color(254, 244, 222));
            futuresAlertBadge.setForeground(new Color(166, 98, 8));
        }
    }

    void restoreBarkEndpoint() {
        xPostWorker.submit(() -> {
            try {
                if (!WalletVault.hasBarkEndpoint()) {
                    SwingUtilities.invokeLater(this::updateFuturesAlertBadge);
                    return;
                }
                String loaded = WalletVault.loadBarkEndpoint();
                if (!loaded.isEmpty()) {
                    savedBarkEndpoint = loaded;
                    append("已从 " + WalletVault.storageDisplayName() + " 恢复 iPhone Bark 手机推送密钥。");
                }
                SwingUtilities.invokeLater(this::updateFuturesAlertBadge);
            } catch (Exception ex) {
                append("读取 Bark 推送密钥失败：" + ex.getMessage());
            }
        });
    }

    void openMobileBoardGuideDialog() {
        String url = (futuresAlertRules.mobileBoardUrl() == null || futuresAlertRules.mobileBoardUrl().isBlank())
            ? MobilePushNotifier.DEFAULT_MOBILE_BOARD_URL
            : futuresAlertRules.mobileBoardUrl().trim();
        JPanel box = new JPanel(new BorderLayout(0, 10));
        box.setPreferredSize(new Dimension(540, 260));
        JLabel info = new JLabel("<html><b>📱 AlphaDesk iPhone 免签名 · 永不过期全屏手机看板 (PWA)</b><br><br>"
            + "无需 Sideloadly、无需苹果开发者证书、永远不会 7 天掉签：<br>"
            + "1. 在 iPhone 自带 <b>Safari 浏览器</b> 打开下方网址：<br>"
            + "&nbsp;&nbsp;&nbsp;&nbsp;<font color='#108f6e'><b>" + url + "</b></font><br>"
            + "2. 点击 Safari 底部的 <b>「分享」</b> 按钮 -> 选择 <b>「添加到主屏幕 (Add to Home Screen)」</b>。<br>"
            + "3. 桌面上会出现独立的深色 <b>AlphaDesk</b> 图标，点开即为沉浸式原生全屏（含全链合约异动评分、BSC 0x73d8 筹码穿透、1h 战报生图）。<br>"
            + "4. 配合 <b>Bark 推送</b>：手机锁屏收到高分异动通知时，点一下横幅就会自动拉起看板并直接弹出该币的全景作战卡！</html>");
        info.setFont(new Font(UI_FONT_NAME, Font.PLAIN, 13));
        box.add(info, BorderLayout.CENTER);

        Object[] opts = {"复制手机看板链接", "在电脑浏览器预览", "去配置 Bark 手机推送", "关闭"};
        int ch = JOptionPane.showOptionDialog(this, box, "手机全屏看板 (iOS Safari 添加到主屏幕)",
            JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, opts, opts[0]);
        if (ch == 0) {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(url), null);
            futuresStatus.setText("已复制手机全屏看板链接（可微信/AirDrop发给手机用 Safari 打开并添加到主屏幕）：" + url);
        } else if (ch == 1) {
            try { Desktop.getDesktop().browse(URI.create(url)); } catch (Exception ignored) {}
        } else if (ch == 2) {
            openFuturesAlertConfigDialog();
        }
    }

    void openFuturesAlertConfigDialog() {
        MobilePushNotifier.FuturesAlertRules cur = futuresAlertRules;

        JDialog dlg = new JDialog(this, "🔔 自定义高分提醒参数 & iPhone Bark 实时推送设置", true);
        dlg.setSize(700, 650);
        dlg.setLocationRelativeTo(this);

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBackground(CANVAS);
        root.setBorder(new EmptyBorder(16, 20, 16, 20));

        JPanel form = new JPanel();
        form.setOpaque(false);
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));

        // Card 1: Custom Alert Rule Thresholds
        JPanel ruleCard = card(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(5, 6, 5, 6);
        gc.anchor = GridBagConstraints.WEST;
        gc.fill = GridBagConstraints.HORIZONTAL;

        JCheckBox enableBox = new JCheckBox("启用全链合约异动自动提醒（电脑系统弹窗 + iPhone Bark 锁屏推送）", cur.enabled());
        enableBox.setOpaque(false);
        enableBox.setFont(new Font(UI_FONT_NAME, Font.BOLD, 13));

        JComboBox<String> modeCombo = new JComboBox<>(new String[]{
            "满足「潜力分条件」 【或】 满足「极负费率逼空」（推荐）",
            "严格同时满足全部已启用条件（AND 组合过滤）"
        });
        modeCombo.setSelectedIndex(cur.combineOrExtremeFunding() ? 0 : 1);

        JComboBox<String> stageCombo = new JComboBox<>(new String[]{
            "仅限「起爆甜区」(自动过滤已暴涨画门盘 · 推荐)",
            "起爆甜区 + 强异动",
            "不限阶段（任意合约达到潜力分即提醒）"
        });
        stageCombo.setSelectedIndex(Math.max(0, Math.min(2, cur.stageMode())));

        JSpinner minScoreSpin = new JSpinner(new SpinnerNumberModel(Math.max(50, Math.min(98, cur.minScore())), 50, 98, 1));
        JSpinner minVolSpin = new JSpinner(new SpinnerNumberModel(Math.max(0.0, Math.min(50.0, cur.minVolRatio7d())), 0.0, 50.0, 0.5));
        JSpinner minOi1hSpin = new JSpinner(new SpinnerNumberModel(Math.max(0.0, Math.min(200.0, cur.minOi1hPct())), 0.0, 200.0, 2.0));
        JSpinner maxChg24Spin = new JSpinner(new SpinnerNumberModel(Math.max(0.0, Math.min(500.0, cur.maxChange24hPct())), 0.0, 500.0, 5.0));
        JSpinner extFundSpin = new JSpinner(new SpinnerNumberModel(Math.max(-3.0, Math.min(0.0, cur.extremeFundingPct())), -3.0, 0.0, 0.05));
        JSpinner cooldownSpin = new JSpinner(new SpinnerNumberModel(Math.max(5, Math.min(1440, cur.cooldownMinutes())), 5, 1440, 15));
        JCheckBox chainAnomBox = new JCheckBox("同步将 BSC 站内抢筹 (0x73d8) / 大户增减持 / 聪明钱共振推送到手机 Bark", cur.forwardOnChainAnomalies());
        chainAnomBox.setOpaque(false);

        int rowIdx = 0;
        gc.gridx = 0; gc.gridy = rowIdx++; gc.gridwidth = 4; gc.weightx = 1.0;
        ruleCard.add(enableBox, gc);

        gc.gridy = rowIdx++; gc.gridwidth = 1; gc.weightx = 0;
        ruleCard.add(new JLabel("触发逻辑模式："), gc);
        gc.gridx = 1; gc.gridwidth = 3; gc.weightx = 1.0;
        ruleCard.add(modeCombo, gc);

        gc.gridx = 0; gc.gridy = rowIdx++; gc.gridwidth = 1; gc.weightx = 0;
        ruleCard.add(new JLabel("信号阶段要求："), gc);
        gc.gridx = 1; gc.gridwidth = 3; gc.weightx = 1.0;
        ruleCard.add(stageCombo, gc);

        gc.gridx = 0; gc.gridy = rowIdx; gc.gridwidth = 1; gc.weightx = 0;
        ruleCard.add(new JLabel("最低上涨潜力分 ≥"), gc);
        gc.gridx = 1; gc.weightx = 0.5;
        ruleCard.add(minScoreSpin, gc);
        gc.gridx = 2; gc.weightx = 0;
        ruleCard.add(new JLabel("最低 7日量比 ≥ (0不限)"), gc);
        gc.gridx = 3; gc.weightx = 0.5;
        ruleCard.add(minVolSpin, gc);
        rowIdx++;

        gc.gridx = 0; gc.gridy = rowIdx; gc.weightx = 0;
        ruleCard.add(new JLabel("最低 1h OI增幅% ≥ (0不限)"), gc);
        gc.gridx = 1; gc.weightx = 0.5;
        ruleCard.add(minOi1hSpin, gc);
        gc.gridx = 2; gc.weightx = 0;
        ruleCard.add(new JLabel("最大 24h涨幅% ≤ (0不限·防追高)"), gc);
        gc.gridx = 3; gc.weightx = 0.5;
        ruleCard.add(maxChg24Spin, gc);
        rowIdx++;

        gc.gridx = 0; gc.gridy = rowIdx; gc.weightx = 0;
        ruleCard.add(new JLabel("极负费率阈值% ≤ (0关闭)"), gc);
        gc.gridx = 1; gc.weightx = 0.5;
        ruleCard.add(extFundSpin, gc);
        gc.gridx = 2; gc.weightx = 0;
        ruleCard.add(new JLabel("同币冷却(分·跳涨+6分突破)"), gc);
        gc.gridx = 3; gc.weightx = 0.5;
        ruleCard.add(cooldownSpin, gc);
        rowIdx++;

        gc.gridx = 0; gc.gridy = rowIdx++; gc.gridwidth = 4; gc.weightx = 1.0;
        ruleCard.add(chainAnomBox, gc);

        // Card 2: Apple iOS Bark Push Configuration
        JPanel barkCard = card(new GridBagLayout());
        GridBagConstraints bc = new GridBagConstraints();
        bc.insets = new Insets(5, 6, 5, 6);
        bc.anchor = GridBagConstraints.WEST;
        bc.fill = GridBagConstraints.HORIZONTAL;

        boolean alreadyHasBark = savedBarkEndpoint != null && !savedBarkEndpoint.isEmpty();
        JLabel barkGuide = new JLabel("<html><b>📲 Apple iOS 原生锁屏推送（Bark · 免费免签）</b> — "
            + (alreadyHasBark ? "<font color='#108f6e'>● 已加密绑定 Bark 密钥（留空保持不变）</font>" : "<font color='#a66208'>○ 尚未绑定 Bark 密钥</font>")
            + "<br><font color='#6e7174'>iPhone 在 App Store 搜索下载免费 <b>Bark</b> -> 打开复制首页显示的 Key（或 https://api.day.app/你的Key/）粘贴到下方即可：</font></html>");

        JPasswordField barkKeyField = new JPasswordField(28);
        char defaultEcho = barkKeyField.getEchoChar();
        JCheckBox showKeyBox = new JCheckBox("显示明文");
        showKeyBox.setOpaque(false);
        showKeyBox.addActionListener(e -> barkKeyField.setEchoChar(showKeyBox.isSelected() ? (char) 0 : defaultEcho));

        JComboBox<String> levelCombo = new JComboBox<>(new String[]{
            "时效性通知 Time-Sensitive（突破专注/勿扰模式 · 推荐）",
            "重要警告 Critical（突破手机静音开关强制响铃！）",
            "普通锁屏通知 Active"
        });
        levelCombo.setSelectedIndex(Math.max(0, Math.min(2, cur.barkLevelIndex())));

        JComboBox<String> soundCombo = new JComboBox<>(new String[]{
            "清脆铃声 (bell)",
            "水晶玻璃音 (glass)",
            "急促警报 (alarm)",
            "静音无声 (silence)"
        });
        soundCombo.setSelectedIndex(Math.max(0, Math.min(3, cur.barkSoundIndex())));

        JComboBox<String> clickTargetCombo = new JComboBox<>(new String[]{
            "点通知打开 AlphaDesk 手机全屏看板并弹出该币作战卡（推荐）",
            "点通知直接跳转币安合约页面"
        });
        clickTargetCombo.setSelectedIndex(Math.max(0, Math.min(1, cur.clickTargetIndex())));

        JTextField boardUrlField = new JTextField(
            (cur.mobileBoardUrl() == null || cur.mobileBoardUrl().isBlank()) ? MobilePushNotifier.DEFAULT_MOBILE_BOARD_URL : cur.mobileBoardUrl(),
            30
        );

        int bRow = 0;
        bc.gridx = 0; bc.gridy = bRow++; bc.gridwidth = 3; bc.weightx = 1.0;
        barkCard.add(barkGuide, bc);

        bc.gridy = bRow++; bc.gridwidth = 1; bc.weightx = 0;
        barkCard.add(new JLabel("Bark Key 或推送 URL："), bc);
        bc.gridx = 1; bc.weightx = 1.0;
        barkCard.add(barkKeyField, bc);
        bc.gridx = 2; bc.weightx = 0;
        barkCard.add(showKeyBox, bc);

        bc.gridx = 0; bc.gridy = bRow++; bc.weightx = 0;
        barkCard.add(new JLabel("iOS 通知穿透级别："), bc);
        bc.gridx = 1; bc.gridwidth = 2; bc.weightx = 1.0;
        barkCard.add(levelCombo, bc);

        bc.gridx = 0; bc.gridy = bRow++; bc.gridwidth = 1; bc.weightx = 0;
        barkCard.add(new JLabel("手机响铃提示音："), bc);
        bc.gridx = 1; bc.gridwidth = 2; bc.weightx = 1.0;
        barkCard.add(soundCombo, bc);

        bc.gridx = 0; bc.gridy = bRow++; bc.gridwidth = 1; bc.weightx = 0;
        barkCard.add(new JLabel("点击锁屏横幅跳转："), bc);
        bc.gridx = 1; bc.gridwidth = 2; bc.weightx = 1.0;
        barkCard.add(clickTargetCombo, bc);

        bc.gridx = 0; bc.gridy = bRow++; bc.gridwidth = 1; bc.weightx = 0;
        barkCard.add(new JLabel("手机全屏看板网址："), bc);
        bc.gridx = 1; bc.gridwidth = 2; bc.weightx = 1.0;
        barkCard.add(boardUrlField, bc);

        form.add(ruleCard);
        form.add(Box.createVerticalStrut(10));
        form.add(barkCard);

        java.util.function.Supplier<MobilePushNotifier.FuturesAlertRules> buildRulesFromUi = () ->
            new MobilePushNotifier.FuturesAlertRules(
                enableBox.isSelected(),
                modeCombo.getSelectedIndex() == 0,
                ((Number) minScoreSpin.getValue()).intValue(),
                stageCombo.getSelectedIndex(),
                ((Number) minVolSpin.getValue()).doubleValue(),
                ((Number) minOi1hSpin.getValue()).doubleValue(),
                ((Number) maxChg24Spin.getValue()).doubleValue(),
                ((Number) extFundSpin.getValue()).doubleValue(),
                ((Number) cooldownSpin.getValue()).intValue(),
                chainAnomBox.isSelected(),
                soundCombo.getSelectedIndex(),
                levelCombo.getSelectedIndex(),
                clickTargetCombo.getSelectedIndex(),
                boardUrlField.getText().trim().isEmpty() ? MobilePushNotifier.DEFAULT_MOBILE_BOARD_URL : boardUrlField.getText().trim()
            );

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        btnRow.setOpaque(false);
        JButton testPushBtn = new JButton("📲 发送测试提醒到手机");
        JButton resetCdBtn = new JButton("清空冷却记录");
        JButton clearBarkBtn = new JButton("清除Bark密钥");
        JButton saveBtn = new JButton("保存并生效");
        JButton cancelBtn = new JButton("取消");
        styleButton(testPushBtn, false);
        styleButton(resetCdBtn, false);
        styleButton(clearBarkBtn, false);
        styleButton(saveBtn, true);
        styleButton(cancelBtn, false);

        testPushBtn.addActionListener(e -> {
            MobilePushNotifier.FuturesAlertRules draftRules = buildRulesFromUi.get();
            String typed = new String(barkKeyField.getPassword()).trim();
            String targetBark = !typed.isEmpty() ? typed : savedBarkEndpoint;
            notifySystem("AlphaDesk 本机测试提醒", "当前规则：" + draftRules.summaryBadge(!targetBark.isEmpty()));
            if (targetBark == null || targetBark.isEmpty()) {
                JOptionPane.showMessageDialog(dlg, "已触发电脑本地通知！\n若需测试 iPhone 锁屏推送，请先在上方输入框粘贴 Bark Key。");
                return;
            }
            testPushBtn.setEnabled(false);
            xPostWorker.submit(() -> {
                try {
                    String normalized = MobilePushNotifier.normalizeBarkPushUrl(targetBark);
                    AlphaFuturesMonitor.FuturesRow sampleRow = futuresMonitor.latestRows().isEmpty() ? null : futuresMonitor.latestRows().get(0);
                    String sym = sampleRow != null ? sampleRow.perpSymbol() : "";
                    String jump = mobilePush.targetJumpUrl(sym, draftRules);
                    String body = sampleRow != null
                        ? String.format(Locale.ROOT, "测试成功！当前榜首 $%s [%s] 潜力分 %d · 点击横幅直达手机全屏看板",
                            sampleRow.alphaSymbol(), sampleRow.chainName(), sampleRow.potentialScore())
                        : "测试成功！当全链出现满足你自定义条件的高分异动时，手机将立即收到锁屏提醒，点击直达全屏看板。";
                    mobilePush.sendBarkRaw(normalized, "◈ AlphaDesk 手机推送已连通", "自定义阈值：潜力分 ≥ " + draftRules.minScore(), body, jump, draftRules);
                    SwingUtilities.invokeLater(() -> {
                        testPushBtn.setEnabled(true);
                        JOptionPane.showMessageDialog(dlg, "✓ 已成功发送测试推送到你的 iPhone！\n请查看手机锁屏通知（点一下通知可直接打开手机全屏看板）。\n记得点击「保存并生效」保存密钥与参数。");
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        testPushBtn.setEnabled(true);
                        JOptionPane.showMessageDialog(dlg, "Bark 测试推送失败：" + ex.getMessage());
                    });
                }
            });
        });

        resetCdBtn.addActionListener(e -> {
            mobilePush.clearCooldowns();
            JOptionPane.showMessageDialog(dlg, "已清空所有币种的防刷屏冷却记录，下一轮扫描满足条件将重新提醒。");
        });

        clearBarkBtn.addActionListener(e -> {
            xPostWorker.submit(() -> {
                try {
                    WalletVault.deleteBarkEndpoint();
                    savedBarkEndpoint = "";
                    SwingUtilities.invokeLater(() -> {
                        barkKeyField.setText("");
                        updateFuturesAlertBadge();
                        JOptionPane.showMessageDialog(dlg, "已从 " + WalletVault.storageDisplayName() + " 清除 Bark 密钥。");
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(dlg, "清除失败：" + ex.getMessage()));
                }
            });
        });

        saveBtn.addActionListener(e -> {
            MobilePushNotifier.FuturesAlertRules updated = buildRulesFromUi.get();
            String typedBark = new String(barkKeyField.getPassword()).trim();
            String normalizedBark = null;
            if (!typedBark.isEmpty()) {
                try {
                    normalizedBark = MobilePushNotifier.normalizeBarkPushUrl(typedBark);
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(dlg, ex.getMessage());
                    return;
                }
            }
            String finalBark = normalizedBark;
            xPostWorker.submit(() -> {
                try {
                    MobilePushNotifier.saveRules(alertRulesFile, updated);
                    futuresAlertRules = updated;
                    if (finalBark != null) {
                        WalletVault.saveBarkEndpoint(finalBark);
                        savedBarkEndpoint = finalBark;
                    }
                    mobilePush.clearCooldowns();
                    SwingUtilities.invokeLater(() -> {
                        updateFuturesAlertBadge();
                        futuresStatus.setText("已保存提醒规则：" + updated.summaryBadge(!savedBarkEndpoint.isEmpty()) + "（点击「自动监控 (60s)」即可后台值守推送）");
                        dlg.dispose();
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(dlg, "保存设置失败：" + ex.getMessage()));
                }
            });
        });

        cancelBtn.addActionListener(e -> dlg.dispose());

        btnRow.add(testPushBtn);
        btnRow.add(resetCdBtn);
        btnRow.add(clearBarkBtn);
        btnRow.add(cancelBtn);
        btnRow.add(saveBtn);

        JScrollPane scroll = new JScrollPane(form);
        scroll.setBorder(null);
        scroll.getViewport().setOpaque(false);
        scroll.setOpaque(false);

        root.add(scroll, BorderLayout.CENTER);
        root.add(btnRow, BorderLayout.SOUTH);
        dlg.setContentPane(root);
        dlg.setVisible(true);
    }

    void populateFuturesTable(List<AlphaFuturesMonitor.FuturesRow> rows) {
        List<? extends RowSorter.SortKey> savedSort = futuresTable.getRowSorter() != null
            ? new ArrayList<>(futuresTable.getRowSorter().getSortKeys()) : List.of();
        String selectedPerp = getSelectedFuturesSymbol();

        futuresRowMap.clear();
        for (AlphaFuturesMonitor.FuturesRow r : rows) {
            futuresRowMap.put(r.perpSymbol(), r);
        }

        futuresModel.setRowCount(0);
        for (AlphaFuturesMonitor.FuturesRow r : rows) {
            String tagSummary = r.tags().stream().map(AlphaFuturesMonitor.TagPill::text).reduce((a, b) -> a + " " + b).orElse("");
            futuresModel.addRow(new Object[]{
                r.alphaSymbol() + " [" + r.chainName() + "]",
                new NumericCell(r.change24hPercent(), "$" + futuresPriceText(r.markPrice()) + " (" + percentText(r.change24hPercent()) + ")"),
                new NumericCell(r.futuresVolume24hUsd(), "$" + compact(r.futuresVolume24hUsd())),
                new NumericCell(r.volumeRatio7d(), Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.1fx", r.volumeRatio7d()) : "加载中"),
                new NumericCell(r.fundingRatePercent(), String.format(Locale.ROOT, "%+.3f%%", r.fundingRatePercent())),
                new NumericCell(r.oiChange1hPercent(), Double.isFinite(r.oiChange1hPercent()) ? String.format(Locale.ROOT, "%+.1f%%", r.oiChange1hPercent()) : "—"),
                tagSummary,
                r.adlRisk(),
                new NumericCell(r.potentialScore(), String.valueOf(r.potentialScore())),
                r.perpSymbol()
            });
        }
        futuresCountBadge.setText("全链 " + rows.size() + " 条");
        if (!savedSort.isEmpty() && futuresTable.getRowSorter() != null) {
            futuresTable.getRowSorter().setSortKeys(savedSort);
        }
        applyFuturesFilter();

        if (selectedPerp != null) {
            for (int vr = 0; vr < futuresTable.getRowCount(); vr++) {
                int mr = futuresTable.convertRowIndexToModel(vr);
                if (selectedPerp.equals(futuresModel.getValueAt(mr, 9))) {
                    futuresTable.setRowSelectionInterval(vr, vr);
                    break;
                }
            }
        }
    }

    String getSelectedFuturesSymbol() {
        int vr = futuresTable.getSelectedRow();
        if (vr < 0) return null;
        return str(futuresModel.getValueAt(futuresTable.convertRowIndexToModel(vr), 9));
    }

    void openSelectedBinanceFuturesWeb() {
        String perp = getSelectedFuturesSymbol();
        if (perp == null) {
            futuresStatus.setText("请先在表格中选中一个合约标的。");
            return;
        }
        try {
            Desktop.getDesktop().browse(URI.create("https://www.binance.com/zh-CN/futures/" + perp));
        } catch (Exception ex) {
            futuresStatus.setText("打开浏览器失败：" + ex.getMessage());
        }
    }

    void openSelectedFuturesCard() {
        String perp = getSelectedFuturesSymbol();
        if (perp == null) {
            futuresStatus.setText("请先在表格中选中一个合约标的（或直接双击任意行）。");
            return;
        }
        AlphaFuturesMonitor.FuturesRow r = futuresRowMap.get(perp);
        if (r == null) return;

        JDialog dlg = new JDialog(this, "合约 × 链上全景作战卡 · " + r.alphaSymbol() + " (" + r.perpSymbol() + ")", false);
        dlg.setSize(760, 560);
        dlg.setLocationRelativeTo(this);

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBackground(CANVAS);
        root.setBorder(new EmptyBorder(18, 20, 18, 20));

        JPanel header = card(new BorderLayout(12, 6));
        JLabel title = new JLabel(r.alphaSymbol() + "  ·  " + r.perpSymbol() + "   [" + r.chainName() + "]"
            + (r.listedBinanceSpot() ? "  · 已上主站现货" : "  · ★ 纯Alpha合约(无主站现货抛压)"));
        title.setFont(new Font("SansSerif", Font.BOLD, 19));
        title.setForeground(INK);
        String stageText = switch (r.stage()) {
            case "SWEET" -> "● 起爆甜区 · 潜力分 " + r.potentialScore();
            case "STRONG" -> "● 强异动 · 潜力分 " + r.potentialScore();
            case "TRAP" -> "● 追高/画门警戒 · 潜力分 " + r.potentialScore();
            case "BEAR" -> "● 空头主导 · 潜力分 " + r.potentialScore();
            default -> "● 常规跟踪 · 潜力分 " + r.potentialScore();
        };
        JLabel scoreBadge = new JLabel(stageText);
        scoreBadge.setFont(new Font(UI_FONT_NAME, Font.BOLD, 16));
        scoreBadge.setForeground("TRAP".equals(r.stage()) || "BEAR".equals(r.stage()) ? RED_DANGER : GREEN);
        header.add(title, BorderLayout.WEST);
        header.add(scoreBadge, BorderLayout.EAST);
        header.add(muted("项目全称：" + r.alphaName() + "   |   链上合约：" + (r.contractAddress().isEmpty() ? "—" : r.contractAddress())
            + "   |   四象限状态：" + r.quadrantLabel()), BorderLayout.SOUTH);

        JTextArea detailArea = new JTextArea();
        detailArea.setEditable(false);
        detailArea.setLineWrap(true);
        detailArea.setWrapStyleWord(true);
        detailArea.setFont(new Font(UI_FONT_NAME, Font.PLAIN, 13));
        detailArea.setBackground(Color.WHITE);
        detailArea.setForeground(INK);
        detailArea.setBorder(new EmptyBorder(12, 14, 12, 14));

        String tagsJoined = r.tags().stream().map(t -> "[" + t.text() + "]").reduce((a, b) -> a + "  " + b).orElse("无");
        StringBuilder sb = new StringBuilder();
        sb.append("【1. 期现三价与资金费率逼空结构】\n");
        sb.append(String.format(Locale.ROOT, "  • 合约标记价 (Mark)  : $%s   (24H 涨跌: %s)%s\n",
            futuresPriceText(r.markPrice()), percentText(r.change24hPercent()),
            r.multiplier() > 1 ? "  [合约乘数 " + r.multiplier() + "X]" : ""));
        sb.append(String.format(Locale.ROOT, "  • 现货指数价 (Index) : $%s   |   链上 Alpha 现价: $%s\n",
            futuresPriceText(r.indexPrice()), futuresPriceText(r.alphaSpotPrice())));
        sb.append(String.format(Locale.ROOT, "  • 期现基差 (Basis)   : %+.3f%%   (%s)\n",
            r.basisPercent(), r.basisPercent() <= -0.25 ? "合约贴水，空头主动砸盘或套保拥挤" : (r.basisPercent() >= 0.25 ? "合约升水，多头情绪高涨" : "期现基本平水")));
        sb.append(String.format(Locale.ROOT, "  • 当前资金费率       : %+.4f%%  |   结算周期: 每 %d 小时一次  |  ADL 自动减仓风险: %s\n\n",
            r.fundingRatePercent(), r.fundingIntervalHours(), r.adlRisk()));

        sb.append("【2. 持仓量 (OI) 异动与期现杠杆撬动比】\n");
        sb.append(String.format(Locale.ROOT, "  • 当前总持仓额 (OI)  : %s   |   24H 合约成交额: $%s   |   7日量比: %s\n",
            Double.isFinite(r.openInterestUsd()) ? "$" + compact(r.openInterestUsd()) : "待加载",
            compact(r.futuresVolume24hUsd()),
            Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.2fx", r.volumeRatio7d()) : "待加载"));
        sb.append(String.format(Locale.ROOT, "  • OI 多周期增速      : 1h %s   |   4h %s   |   24h %s\n",
            Double.isFinite(r.oiChange1hPercent()) ? percentText(r.oiChange1hPercent()) : "—",
            Double.isFinite(r.oiChange4hPercent()) ? percentText(r.oiChange4hPercent()) : "—",
            Double.isFinite(r.oiChange24hPercent()) ? percentText(r.oiChange24hPercent()) : "—"));
        sb.append(String.format(Locale.ROOT, "  • 流通市值 (MC)      : $%s   |   OI ÷ 流通市值: %s\n",
            compact(r.marketCapUsd()),
            Double.isFinite(r.oiToMarketCapPercent()) ? String.format(Locale.ROOT, "%.1f%%", r.oiToMarketCapPercent()) : "—"));
        sb.append(String.format(Locale.ROOT, "  • 链上池子流动性     : $%s   |   OI ÷ 链上池子撬动比: %s\n\n",
            compact(r.chainLiquidityUsd()),
            Double.isFinite(r.oiToChainLiqRatio()) ? String.format(Locale.ROOT, "%.1fx (合约体量是链上池子的 %.1f 倍)", r.oiToChainLiqRatio(), r.oiToChainLiqRatio()) : "—"));

        sb.append("【3. 主力大户 vs 散户多空博弈 & 链上筹码联动】\n");
        sb.append(String.format(Locale.ROOT, "  • 大户持仓多空比     : %s   |   全网散户账户多空比: %s\n",
            Double.isFinite(r.topTraderLsRatio()) ? String.format(Locale.ROOT, "%.2f", r.topTraderLsRatio()) : "—",
            Double.isFinite(r.retailLsRatio()) ? String.format(Locale.ROOT, "%.2f", r.retailLsRatio()) : "—"));
        if ("56".equals(r.chainId())) {
            sb.append(String.format(Locale.ROOT, "  • BSC 币安Alpha总仓  : %s\n",
                r.bscAlphaCustodyPercent() != null
                    ? String.format(Locale.ROOT, "0x73d8 站内锁定 %.2f%% 总量（可在 BSC 持仓异动页实时追踪净流入/流出）", r.bscAlphaCustodyPercent())
                    : "点击下方「打开 BSC 链上详情/筹码」可读取 0x73d8 站内实时锁筹率"));
        }
        sb.append("  • 触发异动信号标签   : ").append(tagsJoined).append("\n");
        detailArea.setText(sb.toString());
        detailArea.setCaretPosition(0);

        JPanel detailCard = card(new BorderLayout());
        detailCard.add(new JScrollPane(detailArea), BorderLayout.CENTER);

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btnRow.setOpaque(false);
        JButton openPerpBtn = new JButton("打开币安合约页 (" + r.perpSymbol() + ")");
        JButton openDexBtn = new JButton("打开 DEX Screener 查链上池");
        JButton copyAddrBtn = new JButton("复制链上合约地址");
        styleButton(openPerpBtn, true);
        styleButton(openDexBtn, false);
        styleButton(copyAddrBtn, false);

        openPerpBtn.addActionListener(ev -> {
            try { Desktop.getDesktop().browse(URI.create("https://www.binance.com/zh-CN/futures/" + r.perpSymbol())); }
            catch (Exception ignored) {}
        });
        openDexBtn.addActionListener(ev -> {
            String slug = switch (r.chainName()) {
                case "BSC" -> "bsc";
                case "Ethereum" -> "ethereum";
                case "Solana" -> "solana";
                case "Base" -> "base";
                case "Arbitrum" -> "arbitrum";
                case "Sui" -> "sui";
                default -> "";
            };
            String url = (!slug.isEmpty() && !r.contractAddress().isEmpty())
                ? "https://dexscreener.com/" + slug + "/" + r.contractAddress()
                : "https://dexscreener.com/search?q=" + URLEncoder.encode(r.alphaSymbol(), StandardCharsets.UTF_8);
            try { Desktop.getDesktop().browse(URI.create(url)); }
            catch (Exception ignored) {}
        });
        copyAddrBtn.addActionListener(ev -> {
            if (!r.contractAddress().isEmpty()) {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                    new java.awt.datatransfer.StringSelection(r.contractAddress()), null);
                JOptionPane.showMessageDialog(dlg, "已复制 " + r.chainName() + " 合约地址：\n" + r.contractAddress());
            }
        });

        if ("56".equals(r.chainId()) && r.contractAddress().toLowerCase(Locale.ROOT).matches("0x[0-9a-f]{40}")) {
            JButton openBscBtn = new JButton("打开 BSC 链上详情/筹码页");
            styleButton(openBscBtn, false);
            openBscBtn.addActionListener(ev -> {
                String addr = r.contractAddress().toLowerCase(Locale.ROOT);
                if (!lastTokens.containsKey(addr) && !customContracts.contains(addr) && customContracts.size() < MAX_CUSTOM_CONTRACTS) {
                    customContracts.add(addr);
                    try { saveCustomContracts(); } catch (IOException ignored) {}
                }
                worker.submit(() -> {
                    if (!lastTokens.containsKey(addr)) poll();
                    openDetailByAddress(addr);
                });
            });
            btnRow.add(openBscBtn);
        }
        btnRow.add(copyAddrBtn);
        btnRow.add(openDexBtn);
        btnRow.add(openPerpBtn);

        root.add(header, BorderLayout.NORTH);
        root.add(detailCard, BorderLayout.CENTER);
        root.add(btnRow, BorderLayout.SOUTH);
        dlg.setContentPane(root);
        dlg.setVisible(true);
    }

    static String futuresPriceText(double x) {
        if (!Double.isFinite(x) || x <= 0) return "—";
        if (x >= 100) return String.format(Locale.ROOT, "%,.2f", x);
        if (x >= 1) return String.format(Locale.ROOT, "%.4f", x);
        if (x >= 0.01) return String.format(Locale.ROOT, "%.5f", x);
        return priceText(x);
    }

    final class FuturesCellCanvas extends JComponent implements javax.swing.table.TableCellRenderer {
        private AlphaFuturesMonitor.FuturesRow rowData;
        private int modelCol;
        private boolean selected;

        FuturesCellCanvas() {
            setOpaque(true);
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus, int viewRow, int viewCol) {
            this.selected = isSelected;
            this.modelCol = table.convertColumnIndexToModel(viewCol);
            int mr = table.convertRowIndexToModel(viewRow);
            String perpSym = str(futuresModel.getValueAt(mr, 9));
            this.rowData = futuresRowMap.get(perpSym);
            setBackground(isSelected ? table.getSelectionBackground() : Color.WHITE);
            if (rowData != null) {
                setToolTipText(String.format(Locale.ROOT,
                    "%s (%s · %s) | 四象限：%s | 基差：%+.2f%% | OI/市值：%s | 双击打开作战卡",
                    rowData.alphaSymbol(), rowData.perpSymbol(), rowData.chainName(), rowData.quadrantLabel(),
                    rowData.basisPercent(),
                    Double.isFinite(rowData.oiToMarketCapPercent()) ? String.format(Locale.ROOT, "%.1f%%", rowData.oiToMarketCapPercent()) : "—"));
            } else {
                setToolTipText(null);
            }
            return this;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setColor(getBackground());
                g2.fillRect(0, 0, getWidth(), getHeight());

                AlphaFuturesMonitor.FuturesRow r = rowData;
                if (r == null) return;

                int w = getWidth(), h = getHeight();
                switch (modelCol) {
                    case 0 -> paintSymbolAndChain(g2, r, w, h);
                    case 1 -> paintTwoLinesRight(g2,
                        "$" + futuresPriceText(r.markPrice()), INK, true,
                        percentText(r.change24hPercent()), r.change24hPercent() >= 0 ? GREEN : RED_DANGER, true, w, h);
                    case 2 -> {
                        boolean highTurn = r.marketCapUsd() > 0 && r.futuresVolume24hUsd() >= r.marketCapUsd() * 2.0;
                        paintTwoLinesRight(g2,
                            r.marketCapUsd() > 0 ? "$" + compact(r.marketCapUsd()) : "—", INK, true,
                            "量 $" + compact(r.futuresVolume24hUsd()), highTurn ? new Color(15, 118, 148) : MUTED, highTurn, w, h);
                    }
                    case 3 -> {
                        boolean hot = Double.isFinite(r.volumeRatio7d()) && r.volumeRatio7d() >= 3.0;
                        String top = Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.1fx", r.volumeRatio7d()) : "…";
                        paintTwoLinesRight(g2,
                            top, hot ? new Color(186, 102, 8) : INK, true,
                            "7日量比", MUTED, false, w, h);
                    }
                    case 4 -> {
                        String fundTxt = String.format(Locale.ROOT, "%+.3f%%", r.fundingRatePercent())
                            + (r.fundingIntervalHours() < 8 ? " (" + r.fundingIntervalHours() + "h)" : "");
                        Color fundColor = r.fundingRatePercent() <= -0.05 ? GREEN
                            : (r.fundingRatePercent() >= 0.08 ? RED_DANGER : INK);
                        String oi24Txt = Double.isFinite(r.oiChange24hPercent())
                            ? String.format(Locale.ROOT, "OI %+.1f%%", r.oiChange24hPercent()) : "OI —";
                        Color oi24Color = Double.isFinite(r.oiChange24hPercent())
                            ? (r.oiChange24hPercent() >= 15.0 ? GREEN : (r.oiChange24hPercent() <= -10.0 ? RED_DANGER : MUTED))
                            : MUTED;
                        paintTwoLinesRight(g2, fundTxt, fundColor, true, oi24Txt, oi24Color, true, w, h);
                    }
                    case 5 -> {
                        String l1 = Double.isFinite(r.oiChange1hPercent())
                            ? String.format(Locale.ROOT, "1h %+.1f%%%s", r.oiChange1hPercent(),
                                Double.isFinite(r.oiChange4hPercent()) ? String.format(Locale.ROOT, " · 4h %+.0f%%", r.oiChange4hPercent()) : "")
                            : r.quadrantLabel();
                        Color c1 = (Double.isFinite(r.oiChange1hPercent()) && r.oiChange1hPercent() >= 8.0) ? GREEN
                            : ((Double.isFinite(r.oiChange1hPercent()) && r.oiChange1hPercent() <= -5.0) ? RED_DANGER : INK);
                        String l2 = (Double.isFinite(r.topTraderLsRatio()) && Double.isFinite(r.retailLsRatio()))
                            ? String.format(Locale.ROOT, "大户%.2f / 散%.2f", r.topTraderLsRatio(), r.retailLsRatio())
                            : r.quadrantLabel();
                        boolean whaleDiv = Double.isFinite(r.topTraderLsRatio()) && Double.isFinite(r.retailLsRatio())
                            && r.topTraderLsRatio() >= 1.30 && r.retailLsRatio() <= 0.78;
                        paintTwoLinesRight(g2, l1, c1, true, l2, whaleDiv ? new Color(108, 52, 186) : MUTED, whaleDiv, w, h);
                    }
                    case 6 -> paintSignalPills(g2, r.tags(), w, h);
                    case 7 -> paintAdlBadge(g2, r.adlRisk(), w, h);
                    case 8 -> paintPotentialScore(g2, r, w, h);
                }
            } finally {
                g2.dispose();
            }
        }

        private void paintSymbolAndChain(Graphics2D g2, AlphaFuturesMonitor.FuturesRow r, int w, int h) {
            int x = 10;
            g2.setFont(new Font("SansSerif", Font.BOLD, 14));
            g2.setColor(INK);
            String symDisp = r.multiplier() > 1 ? r.alphaSymbol() + "·" + r.multiplier() + "X" : r.alphaSymbol();
            FontMetrics fmSym = g2.getFontMetrics();
            int y1 = 24;
            g2.drawString(symDisp, x, y1);

            int bx = x + fmSym.stringWidth(symDisp) + 6;
            g2.setFont(new Font("SansSerif", Font.BOLD, 10));
            FontMetrics fmChain = g2.getFontMetrics();
            String ch = r.chainName();
            int bw = fmChain.stringWidth(ch) + 10;
            int bh = 16;
            Color chainBg = switch (ch) {
                case "BSC" -> new Color(254, 243, 214);
                case "Ethereum" -> new Color(231, 237, 252);
                case "Solana" -> new Color(236, 229, 253);
                case "Base" -> new Color(225, 240, 255);
                default -> new Color(238, 241, 240);
            };
            Color chainFg = switch (ch) {
                case "BSC" -> new Color(166, 104, 6);
                case "Ethereum" -> new Color(54, 82, 172);
                case "Solana" -> new Color(108, 52, 186);
                case "Base" -> new Color(22, 98, 186);
                default -> MUTED;
            };
            if (bx + bw < w - 4) {
                g2.setColor(chainBg);
                g2.fillRoundRect(bx, y1 - 12, bw, bh, 7, 7);
                g2.setColor(chainFg);
                g2.drawString(ch, bx + 5, y1 - 1);
            }

            g2.setFont(new Font("SansSerif", Font.PLAIN, 11));
            String sub = r.alphaName();
            if (sub.length() > 16) sub = sub.substring(0, 15) + "…";
            if (!r.listedBinanceSpot()) sub = sub + " · ★纯Alpha";
            g2.setColor(!r.listedBinanceSpot() ? new Color(16, 122, 96) : MUTED);
            g2.drawString(sub, x, 44);
        }

        private void paintTwoLinesRight(
            Graphics2D g2,
            String line1, Color c1, boolean bold1,
            String line2, Color c2, boolean bold2,
            int w, int h
        ) {
            int padRight = 10;
            g2.setFont(new Font("SansSerif", bold1 ? Font.BOLD : Font.PLAIN, 13));
            g2.setColor(c1);
            FontMetrics fm1 = g2.getFontMetrics();
            g2.drawString(line1, Math.max(4, w - padRight - fm1.stringWidth(line1)), 24);

            g2.setFont(new Font("SansSerif", bold2 ? Font.BOLD : Font.PLAIN, 11));
            g2.setColor(c2);
            FontMetrics fm2 = g2.getFontMetrics();
            g2.drawString(line2, Math.max(4, w - padRight - fm2.stringWidth(line2)), 43);
        }

        private void paintSignalPills(Graphics2D g2, List<AlphaFuturesMonitor.TagPill> pills, int w, int h) {
            if (pills == null || pills.isEmpty()) return;
            g2.setFont(new Font("SansSerif", Font.BOLD, 11));
            FontMetrics fm = g2.getFontMetrics();
            int x = 8, y = 8, pillH = 20, gapX = 5, gapY = 4;
            for (AlphaFuturesMonitor.TagPill pill : pills) {
                int pw = fm.stringWidth(pill.text()) + 12;
                if (x + pw > w - 6 && x > 8) {
                    x = 8;
                    y += pillH + gapY;
                    if (y + pillH > h - 2) break;
                }
                Color fill, border, fg;
                switch (pill.tone()) {
                    case "amber" -> { fill = new Color(254, 244, 222); border = new Color(232, 172, 68); fg = new Color(168, 96, 8); }
                    case "green" -> { fill = new Color(226, 247, 238); border = new Color(56, 178, 130); fg = new Color(11, 118, 82); }
                    case "cyan"  -> { fill = new Color(227, 244, 252); border = new Color(68, 162, 212); fg = new Color(15, 106, 152); }
                    case "purple"-> { fill = new Color(241, 233, 253); border = new Color(152, 108, 224); fg = new Color(98, 48, 176); }
                    case "red"   -> { fill = new Color(255, 232, 235); border = new Color(222, 86, 98); fg = new Color(182, 34, 48); }
                    default      -> { fill = new Color(242, 244, 243); border = new Color(210, 215, 212); fg = MUTED; }
                }
                g2.setColor(fill);
                g2.fillRoundRect(x, y, pw, pillH, 8, 8);
                g2.setColor(border);
                g2.drawRoundRect(x, y, pw, pillH, 8, 8);
                g2.setColor(fg);
                int ty = y + (pillH + fm.getAscent() - fm.getDescent()) / 2 - 1;
                g2.drawString(pill.text(), x + 6, ty);
                x += pw + gapX;
            }
        }

        private void paintAdlBadge(Graphics2D g2, String adl, int w, int h) {
            g2.setFont(new Font("SansSerif", Font.BOLD, 11));
            FontMetrics fm = g2.getFontMetrics();
            int bw = Math.max(28, fm.stringWidth(adl) + 12);
            int bh = 22;
            int bx = (w - bw) / 2;
            int by = (h - bh) / 2;
            Color fill, border, fg;
            if ("高".equals(adl)) {
                fill = new Color(255, 231, 234); border = new Color(220, 82, 95); fg = RED_DANGER;
            } else if ("中".equals(adl)) {
                fill = new Color(254, 243, 218); border = new Color(230, 170, 62); fg = new Color(172, 98, 8);
            } else {
                fill = new Color(242, 244, 243); border = new Color(214, 219, 216); fg = MUTED;
            }
            g2.setColor(fill);
            g2.fillRoundRect(bx, by, bw, bh, 8, 8);
            g2.setColor(border);
            g2.drawRoundRect(bx, by, bw, bh, 8, 8);
            g2.setColor(fg);
            g2.drawString(adl, bx + (bw - fm.stringWidth(adl)) / 2, by + (bh + fm.getAscent() - fm.getDescent()) / 2 - 1);
        }

        private void paintPotentialScore(Graphics2D g2, AlphaFuturesMonitor.FuturesRow r, int w, int h) {
            Color barColor = switch (r.stage()) {
                case "SWEET" -> GREEN;
                case "STRONG" -> new Color(218, 146, 18);
                case "TRAP" -> RED_DANGER;
                case "BEAR" -> new Color(126, 68, 192);
                default -> new Color(120, 134, 130);
            };
            // Stage indicator dot
            int dotSize = 8;
            int midY = h / 2;
            g2.setColor(barColor);
            g2.fillOval(8, midY - dotSize / 2, dotSize, dotSize);

            // Progress track & fill
            int trackX = 22;
            int scoreSpace = 34;
            int trackW = Math.max(26, w - trackX - scoreSpace - 8);
            int trackH = 7;
            int trackY = midY - trackH / 2;
            g2.setColor(new Color(232, 236, 234));
            g2.fillRoundRect(trackX, trackY, trackW, trackH, 7, 7);

            int fillW = (int) Math.round(trackW * (Math.max(0, Math.min(100, r.potentialScore())) / 100.0));
            if (fillW > 0) {
                g2.setColor(barColor);
                g2.fillRoundRect(trackX, trackY, Math.max(6, fillW), trackH, 7, 7);
            }

            // Score text
            g2.setFont(new Font("SansSerif", Font.BOLD, 15));
            g2.setColor(barColor);
            String sTxt = String.valueOf(r.potentialScore());
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(sTxt, w - 10 - fm.stringWidth(sTxt), midY + (fm.getAscent() - fm.getDescent()) / 2);
        }
    }

    // ==================== 1-Hour Summary & X (Twitter) Publisher Page (v5.2.0) ====================

    JPanel buildXPostPage() {
        JPanel controls = new JPanel();
        controls.setOpaque(false);
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 3));
        row1.setOpaque(false);
        JButton genPreviewBtn = new JButton("立即生成过去1h战报与配图");
        JButton apiSendBtn = new JButton("一键 API 直接发推(含图)");
        JButton semiSendBtn = new JButton("半自动发推(复制图+拉起X)");
        JButton savePngBtn = new JButton("导出高清PNG");
        JButton startAutoBtn = new JButton("开启智能整点自动发推");
        JButton stopAutoBtn = new JButton("停止自动");
        JButton configApiBtn = new JButton("配置 X 官方 API 密钥");

        styleButton(genPreviewBtn, false);
        styleButton(apiSendBtn, false);
        styleButton(semiSendBtn, false);
        styleButton(savePngBtn, false);
        styleButton(startAutoBtn, true);
        styleButton(stopAutoBtn, false);
        styleButton(configApiBtn, false);

        row1.add(genPreviewBtn);
        row1.add(apiSendBtn);
        row1.add(semiSendBtn);
        row1.add(savePngBtn);
        row1.add(startAutoBtn);
        row1.add(stopAutoBtn);
        row1.add(configApiBtn);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 9, 3));
        row2.setOpaque(false);
        addField(row2, "入选潜力分≥", xMinScoreSpinner);
        addField(row2, "定时间隔(分)", xIntervalMinSpinner);
        addField(row2, "推文模板", xStyleCombo);
        for (JCheckBox cb : List.of(xAlignHourBox, xSkipCalmBox, xAttachCardBox, xSemiAutoPopupBox)) {
            cb.setOpaque(false);
            row2.add(cb);
        }
        xCredStatusLabel.setFont(new Font(UI_FONT_NAME, Font.BOLD, 12));
        xCredStatusLabel.setForeground(MUTED);
        row2.add(xCredStatusLabel);

        controls.add(row1);
        controls.add(row2);

        genPreviewBtn.addActionListener(e -> xPostWorker.submit(() -> generateHourlyPreview(true)));
        xStyleCombo.addActionListener(e -> {
            if (!futuresMonitor.latestRows().isEmpty()) {
                xPostWorker.submit(() -> generateHourlyPreview(false));
            }
        });
        apiSendBtn.addActionListener(e -> publishCurrentDraftApi());
        semiSendBtn.addActionListener(e -> publishCurrentDraftSemiAuto());
        savePngBtn.addActionListener(e -> exportCurrentCardPng());
        startAutoBtn.addActionListener(e -> startXAutoPosting());
        stopAutoBtn.addActionListener(e -> stopXAutoPosting());
        configApiBtn.addActionListener(e -> openXCredentialsDialog());

        // Left pane: Editable Tweet Draft + Live Weighted Counter + History Table
        xDraftArea.setLineWrap(true);
        xDraftArea.setWrapStyleWord(true);
        xDraftArea.setFont(new Font(UI_FONT_NAME, Font.PLAIN, 14));
        xDraftArea.setBorder(new EmptyBorder(10, 12, 10, 12));
        xDraftArea.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { refreshXWeightCounter(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { refreshXWeightCounter(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { refreshXWeightCounter(); }
        });

        JPanel draftHeader = new JPanel(new BorderLayout());
        draftHeader.setOpaque(false);
        draftHeader.add(muted("推文文案预览（发布前可自由手动微调 · 中文/全角占2权重，英文/$符号占1权重）"), BorderLayout.WEST);
        xWeightLabel.setFont(new Font(UI_FONT_NAME, Font.BOLD, 12));
        draftHeader.add(xWeightLabel, BorderLayout.EAST);

        JPanel draftBox = new JPanel(new BorderLayout(0, 6));
        draftBox.setOpaque(false);
        draftBox.add(draftHeader, BorderLayout.NORTH);
        JScrollPane draftScroll = new JScrollPane(xDraftArea);
        draftScroll.setPreferredSize(new Dimension(480, 185));
        draftBox.add(draftScroll, BorderLayout.CENTER);

        // Configure History Table
        styleTable(xHistoryTable);
        xHistoryTable.setRowHeight(34);
        xHistoryTable.getColumnModel().removeColumn(xHistoryTable.getColumnModel().getColumn(4));
        xHistoryTable.getColumnModel().getColumn(0).setPreferredWidth(115);
        xHistoryTable.getColumnModel().getColumn(1).setPreferredWidth(80);
        xHistoryTable.getColumnModel().getColumn(2).setPreferredWidth(110);
        xHistoryTable.getColumnModel().getColumn(3).setPreferredWidth(240);
        xHistoryTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2 && xHistoryTable.getSelectedRow() >= 0) {
                    int mr = xHistoryTable.convertRowIndexToModel(xHistoryTable.getSelectedRow());
                    String url = str(xHistoryModel.getValueAt(mr, 4));
                    if (url.startsWith("https://")) {
                        try { Desktop.getDesktop().browse(URI.create(url)); }
                        catch (Exception ignored) {}
                    }
                }
            }
        });

        JPanel histBox = new JPanel(new BorderLayout(0, 6));
        histBox.setOpaque(false);
        histBox.add(muted("发推与整点巡检记录（双击已发记录可直接在浏览器打开对应 X 推文）"), BorderLayout.NORTH);
        histBox.add(new JScrollPane(xHistoryTable), BorderLayout.CENTER);

        JSplitPane leftSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, draftBox, histBox);
        leftSplit.setDividerLocation(225);
        leftSplit.setResizeWeight(0.42);
        leftSplit.setBorder(null);

        // Right pane: Live 1200x675 HD Dark Quant Card Preview
        JPanel rightBox = new JPanel(new BorderLayout(0, 6));
        rightBox.setOpaque(false);
        rightBox.add(muted("1200×675 深色量化排行榜高清配图实时预览（API 自动附带上传 · 半自动模式自动复制到系统剪贴板供 Cmd+V / Ctrl+V 粘贴）"), BorderLayout.NORTH);
        rightBox.add(xCardPreview, BorderLayout.CENTER);

        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftSplit, rightBox);
        mainSplit.setDividerLocation(530);
        mainSplit.setResizeWeight(0.38);
        mainSplit.setBorder(null);

        JPanel mainCard = card(new BorderLayout(0, 10));
        mainCard.add(controls, BorderLayout.NORTH);
        mainCard.add(mainSplit, BorderLayout.CENTER);
        mainCard.add(xPostStatus, BorderLayout.SOUTH);

        return page(
            "过去 1 小时智能总结 · X (推特) 自动发布",
            "智能筛选全链起爆甜区与负费率轧空 + BSC 站内抢筹流向 · 自动生成 1200×675 深色量化战报配图 · 支持官方 X API 无人值守 & 浏览器半自动双模式",
            mainCard
        );
    }

    static final class CardPreviewPanel extends JPanel {
        private volatile BufferedImage image;

        CardPreviewPanel() {
            setBackground(new Color(14, 18, 24));
            setPreferredSize(new Dimension(680, 400));
        }

        void setImage(BufferedImage img) {
            this.image = img;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                BufferedImage img = this.image;
                int w = getWidth(), h = getHeight();
                if (img == null) {
                    g2.setColor(new Color(145, 156, 172));
                    g2.setFont(new Font(UI_FONT_NAME, Font.PLAIN, 14));
                    String tip = "正在准备 1200×675 深色量化战报配图预览…";
                    FontMetrics fm = g2.getFontMetrics();
                    g2.drawString(tip, Math.max(12, (w - fm.stringWidth(tip)) / 2), h / 2);
                    return;
                }
                double scale = Math.min((w - 16.0) / img.getWidth(), (h - 16.0) / img.getHeight());
                int dw = Math.max(1, (int) Math.round(img.getWidth() * scale));
                int dh = Math.max(1, (int) Math.round(img.getHeight() * scale));
                int dx = (w - dw) / 2, dy = (h - dh) / 2;
                g2.drawImage(img, dx, dy, dw, dh, null);
            } finally {
                g2.dispose();
            }
        }
    }

    void refreshXWeightCounter() {
        int weight = TwitterPublisher.weightedLength(xDraftArea.getText());
        boolean longMode = xStyleCombo.getSelectedIndex() == 2;
        if (longMode) {
            xWeightLabel.setText("X 权重字数：" + weight + "（蓝标长文模式）");
            xWeightLabel.setForeground(GREEN);
        } else {
            boolean ok = weight <= TwitterPublisher.STANDARD_MAX_WEIGHT;
            xWeightLabel.setText("X 权重字数：" + weight + " / 280 " + (ok ? "✓" : "⚠ 超出普通号上限"));
            xWeightLabel.setForeground(ok ? GREEN : RED_DANGER);
        }
    }

    HourlyTweetComposer.ComposeOptions currentXComposeOptions() {
        return new HourlyTweetComposer.ComposeOptions(
            ((Number) xMinScoreSpinner.getValue()).intValue(),
            xStyleCombo.getSelectedIndex(),
            xSkipCalmBox.isSelected()
        );
    }

    List<PositionAnomalyMonitor.AnomalyEvent> collectPastHourAnomalies() {
        long nowMs = System.currentTimeMillis();
        while (!recentAnomaliesWindow.isEmpty() && nowMs - recentAnomaliesWindow.peekFirst().atMs() > 3600_000L) {
            recentAnomaliesWindow.pollFirst();
        }
        List<PositionAnomalyMonitor.AnomalyEvent> list = new ArrayList<>();
        for (TimedAnomaly ta : recentAnomaliesWindow) list.add(ta.event());
        return list;
    }

    HourlyTweetComposer.ComposedDraft buildFreshHourlyDraft(boolean forceNetworkRefresh) throws Exception {
        long now = System.currentTimeMillis();
        if (forceNetworkRefresh || futuresMonitor.latestRows().isEmpty() || now - lastFuturesRefreshAtMs > 180_000L) {
            SwingUtilities.invokeLater(() -> xPostStatus.setText("正在同步全链 Alpha 永续合约最新 1h OI、量比与资金费率数据…"));
            List<AlphaFuturesMonitor.FuturesRow> refreshed = futuresMonitor.refreshAll(anomalyMonitor, phaseRows ->
                SwingUtilities.invokeLater(() -> populateFuturesTable(phaseRows))
            );
            lastFuturesRefreshAtMs = System.currentTimeMillis();
            return tweetComposer.compose(refreshed, collectPastHourAnomalies(), currentXComposeOptions());
        }
        return tweetComposer.compose(futuresMonitor.latestRows(), collectPastHourAnomalies(), currentXComposeOptions());
    }

    void generateHourlyPreview(boolean forceRefresh) {
        try {
            HourlyTweetComposer.ComposedDraft draft = buildFreshHourlyDraft(forceRefresh);
            currentXDraft = draft;
            String qualMsg = draft.qualifiedForAutoPost()
                ? "✓ 满足智能推送条件（主推：" + draft.headlineSymbols() + "）"
                : "⏸ 当前属平淡/冷却行情（" + draft.skipReason() + " · 自动整点模式将跳过，你仍可手动发布）";
            SwingUtilities.invokeLater(() -> {
                xDraftArea.setText(draft.tweetText());
                xDraftArea.setCaretPosition(0);
                refreshXWeightCounter();
                xCardPreview.setImage(draft.cardImage());
                xPostStatus.setText("已生成过去 1h 总结与 1200×675 深色战报配图 · " + qualMsg + " · " + LocalTime.now().format(CLOCK));
            });
        } catch (Exception ex) {
            SwingUtilities.invokeLater(() -> xPostStatus.setText("生成 1h 总结失败：" + ex.getMessage()));
        }
    }

    void publishCurrentDraftApi() {
        TwitterPublisher.XCredentials creds = savedXCreds;
        if (creds == null || !creds.isComplete()) {
            int ans = JOptionPane.showConfirmDialog(this,
                "尚未配置 X (Twitter) 官方 API 密钥。\n\n• 点击「是」现在填写 API 密钥（启用无人值守直接发推）\n• 点击「否」改用免 API「半自动浏览器模式」立即发推",
                "未配置 X API 密钥", JOptionPane.YES_NO_CANCEL_OPTION);
            if (ans == JOptionPane.YES_OPTION) openXCredentialsDialog();
            else if (ans == JOptionPane.NO_OPTION) publishCurrentDraftSemiAuto();
            return;
        }
        String text = xDraftArea.getText().trim();
        if (text.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先点击「立即生成过去1h战报与配图」或输入推文内容。");
            return;
        }
        if (xStyleCombo.getSelectedIndex() != 2 && TwitterPublisher.weightedLength(text) > TwitterPublisher.STANDARD_MAX_WEIGHT) {
            if (JOptionPane.showConfirmDialog(this,
                "当前推文权重字数超过 280（仅 X Premium 蓝标账号可发长文，普通账号会报错）。是否仍继续尝试发送？",
                "字数提示", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        }

        boolean attachImg = xAttachCardBox.isSelected();
        xPostStatus.setText("正在通过 X 官方 API v2 上传高清配图并发布推文…");
        xPostWorker.submit(() -> {
            try {
                HourlyTweetComposer.ComposedDraft draft = currentXDraft;
                if (draft == null && attachImg) {
                    draft = buildFreshHourlyDraft(false);
                    currentXDraft = draft;
                }
                byte[] png = (attachImg && draft != null) ? draft.cardPngBytes() : null;
                TwitterPublisher.TweetResult res = twitterPublisher.postTweet(text, png, creds);
                if (draft != null) tweetComposer.markPublished(draft.featuredRows());
                String syms = draft != null ? draft.headlineSymbols() : "手动推文";
                String desc = (res.mediaAttached() ? "✓ 已发推(含图) " : "✓ 已发推(纯文本) ") + res.tweetUrl() + res.note();
                recordXHistory("手动API", syms, desc, res.tweetUrl());
                append("【X 发推成功】" + syms + " -> " + res.tweetUrl());
                SwingUtilities.invokeLater(() -> xPostStatus.setText(desc));
            } catch (Exception ex) {
                String err = "X API 发推未成功：" + ex.getMessage();
                recordXHistory("手动API失败", "—", err, "");
                SwingUtilities.invokeLater(() -> xPostStatus.setText(err));
            }
        });
    }

    void publishCurrentDraftSemiAuto() {
        xPostWorker.submit(() -> {
            try {
                HourlyTweetComposer.ComposedDraft draft = currentXDraft;
                if (draft == null) {
                    draft = buildFreshHourlyDraft(false);
                    HourlyTweetComposer.ComposedDraft d = draft;
                    currentXDraft = d;
                    SwingUtilities.invokeLater(() -> {
                        xDraftArea.setText(d.tweetText());
                        xCardPreview.setImage(d.cardImage());
                    });
                }
                String textToPost = xDraftArea.getText().trim();
                if (textToPost.isEmpty()) textToPost = draft.tweetText();
                TwitterPublisher.copyImageAndOpenIntent(textToPost, xAttachCardBox.isSelected() ? draft.cardImage() : null);
                tweetComposer.markPublished(draft.featuredRows());
                String pasteShortcut = WalletVault.isMac() ? "Command + V" : "Ctrl + V";
                String msg = "已将 1200×675 高清配图复制到系统剪贴板并打开浏览器：在 X 发推框按 " + pasteShortcut + " 粘贴图片点 Post 即可！";
                recordXHistory("半自动浏览器", draft.headlineSymbols(), "已拉起 X 发推页并复制配图到剪贴板", "https://x.com/compose/post");
                SwingUtilities.invokeLater(() -> xPostStatus.setText(msg));
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> xPostStatus.setText("半自动发推失败：" + ex.getMessage()));
            }
        });
    }

    void exportCurrentCardPng() {
        xPostWorker.submit(() -> {
            try {
                HourlyTweetComposer.ComposedDraft draft = currentXDraft;
                if (draft == null) {
                    draft = buildFreshHourlyDraft(false);
                    currentXDraft = draft;
                }
                Files.createDirectories(xCardsDir);
                String fn = "alphadesk-1h-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".png";
                Path out = xCardsDir.resolve(fn);
                Files.write(out, draft.cardPngBytes());
                final HourlyTweetComposer.ComposedDraft finalDraft = draft;
                SwingUtilities.invokeLater(() -> {
                    xCardPreview.setImage(finalDraft.cardImage());
                    xPostStatus.setText("已导出 1200×675 高清深色战报 PNG：" + out);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> xPostStatus.setText("导出 PNG 失败：" + ex.getMessage()));
            }
        });
    }

    void startXAutoPosting() {
        if (xPostTask != null && !xPostTask.isCancelled()) {
            xPostTask.cancel(false);
        }
        int intervalMin = ((Number) xIntervalMinSpinner.getValue()).intValue();
        long periodSec = intervalMin * 60L;
        long initialDelaySec;
        if (xAlignHourBox.isSelected()) {
            LocalDateTime now = LocalDateTime.now();
            int secIntoHour = now.getMinute() * 60 + now.getSecond();
            if (intervalMin == 60) {
                initialDelaySec = (3600 - secIntoHour) + 8; // 8s past the top of the next hour
            } else {
                long bucketSec = periodSec;
                long epochSec = System.currentTimeMillis() / 1000L;
                initialDelaySec = (bucketSec - (epochSec % bucketSec)) + 8;
            }
        } else {
            initialDelaySec = 5L;
        }

        xPostTask = xPostWorker.scheduleAtFixedRate(this::runScheduledXPostCycle, initialDelaySec, periodSec, TimeUnit.SECONDS);
        String nextAt = LocalTime.now().plusSeconds(initialDelaySec).format(CLOCK);
        String modeDesc = (savedXCreds != null && savedXCreds.isComplete())
            ? "X 官方 API 全自动无人值守发推"
            : "半自动整点战报生成（未填 API Key，到点自动复制配图提醒）";
        String msg = "已开启智能定时发推（间隔 " + intervalMin + " 分钟 · " + modeDesc + " · 下次触发：" + nextAt + "）";
        xPostStatus.setText(msg);
        append(msg);
    }

    void stopXAutoPosting() {
        if (xPostTask != null) xPostTask.cancel(false);
        xPostTask = null;
        xPostStatus.setText("智能整点自动发推已停止。");
        append("智能整点自动发推已停止。");
    }

    void runScheduledXPostCycle() {
        try {
            HourlyTweetComposer.ComposedDraft draft = buildFreshHourlyDraft(true);
            currentXDraft = draft;
            SwingUtilities.invokeLater(() -> {
                xDraftArea.setText(draft.tweetText());
                refreshXWeightCounter();
                xCardPreview.setImage(draft.cardImage());
            });

            if (!draft.qualifiedForAutoPost()) {
                String skipMsg = "行情平淡自动跳过：" + draft.skipReason();
                recordXHistory("整点跳过", "—", skipMsg, "");
                append("【1h智投跳过】" + draft.skipReason());
                SwingUtilities.invokeLater(() -> xPostStatus.setText("整点巡检完成 · " + skipMsg + " · " + LocalTime.now().format(CLOCK)));
                return;
            }

            TwitterPublisher.XCredentials creds = savedXCreds;
            if (creds != null && creds.isComplete()) {
                byte[] png = xAttachCardBox.isSelected() ? draft.cardPngBytes() : null;
                TwitterPublisher.TweetResult res = twitterPublisher.postTweet(draft.tweetText(), png, creds);
                tweetComposer.markPublished(draft.featuredRows());
                String desc = (res.mediaAttached() ? "✓ 自动已发(含图) " : "✓ 自动已发 ") + res.tweetUrl() + res.note();
                recordXHistory("整点自动API", draft.headlineSymbols(), desc, res.tweetUrl());
                append("【1h自动发推成功】" + draft.headlineSymbols() + " -> " + res.tweetUrl());
                notifySystem("AlphaDesk 已自动发推", draft.headlineSymbols() + " 1H 异动战报已发布至 X！");
                SwingUtilities.invokeLater(() -> xPostStatus.setText(desc));
            } else {
                // Semi-auto scheduled fallback
                if (xSemiAutoPopupBox.isSelected()) {
                    TwitterPublisher.copyImageAndOpenIntent(draft.tweetText(), xAttachCardBox.isSelected() ? draft.cardImage() : null);
                } else if (xAttachCardBox.isSelected()) {
                    Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
                        new java.awt.datatransfer.Transferable() {
                            private final Image img = TwitterPublisher.toOpaqueRgb(draft.cardImage());
                            @Override public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors() { return new java.awt.datatransfer.DataFlavor[]{java.awt.datatransfer.DataFlavor.imageFlavor}; }
                            @Override public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor f) { return java.awt.datatransfer.DataFlavor.imageFlavor.equals(f); }
                            @Override public Object getTransferData(java.awt.datatransfer.DataFlavor f) { return img; }
                        }, null);
                }
                recordXHistory("整点就绪(待发)", draft.headlineSymbols(), "战报与配图已生成，点击「半自动发推」即可发布", "");
                notifySystem("1H 战报已生成 · " + draft.headlineSymbols(), "发现高分异动标的，配图已就绪，可一键发推！");
                SwingUtilities.invokeLater(() -> xPostStatus.setText("整点发现异动 (" + draft.headlineSymbols() + ")：已生成文案与高清配图，点击「半自动发推」即可发布！"));
            }
        } catch (Exception ex) {
            String err = "整点自动发推异常：" + ex.getMessage();
            recordXHistory("整点异常", "—", err, "");
            append("【1h自动发推异常】" + ex.getMessage());
            SwingUtilities.invokeLater(() -> xPostStatus.setText(err));
        }
    }

    void openXCredentialsDialog() {
        JPasswordField apiKeyF = new JPasswordField(34);
        JPasswordField apiSecF = new JPasswordField(34);
        JPasswordField accTokF = new JPasswordField(34);
        JPasswordField accSecF = new JPasswordField(34);

        JPanel form = new JPanel(new GridLayout(0, 1, 4, 4));
        form.add(new JLabel("<html><b>配置 X (Twitter) 官方 API v2 密钥（OAuth 1.0a User Context）</b><br>"
            + "<font color='#6e7174'>申请路径：developer.x.com -> 创建 App -> User authentication settings 设为 <b>Read and Write</b><br>"
            + "然后在 Keys and tokens 页生成以下 4 项（加密存储于 " + WalletVault.storageDisplayName() + "，绝不明文落盘）：</font></html>"));
        form.add(new JLabel("1. API Key (Consumer Key)："));
        form.add(apiKeyF);
        form.add(new JLabel("2. API Key Secret (Consumer Secret)："));
        form.add(apiSecF);
        form.add(new JLabel("3. Access Token（须开启 Read and Write 后生成）："));
        form.add(accTokF);
        form.add(new JLabel("4. Access Token Secret："));
        form.add(accSecF);

        Object[] options = {"加密保存到本机", "清除已存密钥", "取消"};
        int choice = JOptionPane.showOptionDialog(this, form, "X (Twitter) API 安全配置",
            JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE, null, options, options[0]);

        if (choice == 0) {
            String k1 = new String(apiKeyF.getPassword()).trim();
            String s1 = new String(apiSecF.getPassword()).trim();
            String t2 = new String(accTokF.getPassword()).trim();
            String s2 = new String(accSecF.getPassword()).trim();
            TwitterPublisher.XCredentials creds = new TwitterPublisher.XCredentials(k1, s1, t2, s2);
            if (!creds.isComplete()) {
                JOptionPane.showMessageDialog(this, "4 项密钥均不能为空且须为合法 ASCII 字符。");
                return;
            }
            xPostWorker.submit(() -> {
                try {
                    WalletVault.saveXCredentials(creds);
                    savedXCreds = creds;
                    SwingUtilities.invokeLater(() -> {
                        updateXCredStatusUi();
                        xPostStatus.setText("X API 密钥已加密保存到 " + WalletVault.storageDisplayName() + "，现可使用全自动无人值守发推！");
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, "保存 X 凭据失败：" + ex.getMessage()));
                }
            });
        } else if (choice == 1) {
            xPostWorker.submit(() -> {
                try {
                    WalletVault.deleteXCredentials();
                    savedXCreds = null;
                    SwingUtilities.invokeLater(() -> {
                        updateXCredStatusUi();
                        xPostStatus.setText("已从 " + WalletVault.storageDisplayName() + " 清除 X API 密钥，自动切换回浏览器半自动模式。");
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> xPostStatus.setText("清除凭据失败：" + ex.getMessage()));
                }
            });
        }
    }

    void restoreXCredentials() {
        xPostWorker.submit(() -> {
            try {
                if (!WalletVault.hasXCredentials()) {
                    SwingUtilities.invokeLater(this::updateXCredStatusUi);
                    return;
                }
                TwitterPublisher.XCredentials loaded = WalletVault.loadXCredentials();
                if (loaded.isComplete()) {
                    savedXCreds = loaded;
                    append("已从 " + WalletVault.storageDisplayName() + " 恢复 X (Twitter) API 凭据。");
                }
                SwingUtilities.invokeLater(this::updateXCredStatusUi);
            } catch (Exception ex) {
                append("读取 X API 凭据失败：" + ex.getMessage());
            }
        });
    }

    void updateXCredStatusUi() {
        boolean ready = savedXCreds != null && savedXCreds.isComplete();
        xCredStatusLabel.setText(ready
            ? "● 已连接 X API（全自动模式就绪）"
            : "○ 未配 API（当前为浏览器半自动模式）");
        xCredStatusLabel.setForeground(ready ? GREEN : MUTED);
    }

    void recordXHistory(String mode, String symbols, String resultText, String url) {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"));
        SwingUtilities.invokeLater(() -> xHistoryModel.insertRow(0, new Object[]{stamp, mode, symbols, resultText, url}));
        try {
            Files.createDirectories(xHistoryFile.getParent());
            String csvLine = stamp + "," + csvSafe(mode) + "," + csvSafe(symbols) + "," + csvSafe(resultText) + "," + csvSafe(url) + "\n";
            Files.writeString(xHistoryFile, csvLine, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    void loadXPostHistory() {
        try {
            if (!Files.exists(xHistoryFile)) return;
            List<String> lines = Files.readAllLines(xHistoryFile, StandardCharsets.UTF_8);
            int start = Math.max(0, lines.size() - 50);
            SwingUtilities.invokeLater(() -> {
                for (int i = lines.size() - 1; i >= start; i--) {
                    String[] p = lines.get(i).split(",", 5);
                    if (p.length >= 4) {
                        xHistoryModel.addRow(new Object[]{p[0], p[1], p[2], p[3], p.length == 5 ? p[4] : ""});
                    }
                }
            });
        } catch (IOException ignored) {}
    }

    private static String csvSafe(String s) {
        return s == null ? "" : s.replace(",", " ").replace("\n", " ").replace("\r", " ").trim();
    }

    JPanel buildAnomalyPage() {
        JPanel controls = new JPanel();
        controls.setOpaque(false);
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 9, 3));
        row1.setOpaque(false);
        JButton scanOnceBtn = new JButton("立即巡检一次"), startAnomBtn = new JButton("开始自动巡检"),
            stopAnomBtn = new JButton("停止巡检"), openChipDetailBtn = new JButton("查看选中项目详情");
        styleButton(scanOnceBtn, false);
        styleButton(startAnomBtn, true);
        styleButton(stopAnomBtn, false);
        styleButton(openChipDetailBtn, false);
        addField(row1, "大户变动阈值(占总量%)", whalePctSpinner);
        addField(row1, "链上大单阈值 $", whaleUsdSpinner);
        autoLinkAnomalyBox.setOpaque(false);
        row1.add(autoLinkAnomalyBox);
        row1.add(scanOnceBtn);
        row1.add(startAnomBtn);
        row1.add(stopAnomBtn);
        row1.add(openChipDetailBtn);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 9, 3));
        row2.setOpaque(false);
        JButton saveWatchBtn = new JButton("保存守护地址"), clearWatchBtn = new JButton("清除");
        styleButton(saveWatchBtn, false);
        styleButton(clearWatchBtn, false);
        row2.add(new JLabel("只读守护钱包（0x地址，无需私钥，留空可选用已连钱包）："));
        row2.add(watchWalletInput);
        row2.add(saveWatchBtn);
        row2.add(clearWatchBtn);
        controls.add(row1);
        controls.add(row2);

        scanOnceBtn.addActionListener(e -> anomalyWorker.submit(() -> runAnomalyCycle(true)));
        startAnomBtn.addActionListener(e -> startAnomalyMonitoring());
        stopAnomBtn.addActionListener(e -> stopAnomalyMonitoring());
        openChipDetailBtn.addActionListener(e -> {
            if (chipTable.getSelectedRow() >= 0) {
                String addr = str(chipModel.getValueAt(chipTable.convertRowIndexToModel(chipTable.getSelectedRow()), 11));
                openDetailByAddress(addr);
            } else if (anomalyTable.getSelectedRow() >= 0) {
                String addr = str(anomalyModel.getValueAt(anomalyTable.convertRowIndexToModel(anomalyTable.getSelectedRow()), 6));
                openDetailByAddress(addr);
            } else {
                anomalyStatus.setText("请先在上方筹码表或下方异动表中选中一个项目。");
            }
        });
        saveWatchBtn.addActionListener(e -> saveWatchWallet());
        clearWatchBtn.addActionListener(e -> {
            watchWalletInput.setText("");
            savedWatchWallet = "";
            try { Files.deleteIfExists(watchWalletFile); } catch (IOException ignored) {}
            anomalyStatus.setText("已清除只读守护钱包地址。");
        });

        // Configure top table: Chip health summary (with Binance Alpha 2.0 custody % & net delta!)
        chipTable.setRowSorter(numericSorter(chipModel, 1, 2, 3, 4, 5, 6, 7, 8));
        chipTable.getColumnModel().removeColumn(chipTable.getColumnModel().getColumn(11));
        styleTable(chipTable);
        chipTable.setRowHeight(36);
        chipTable.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int row, int col) {
                super.getTableCellRendererComponent(table, value, selected, focus, row, col);
                int mc = table.convertColumnIndexToModel(col);
                setHorizontalAlignment((mc >= 1 && mc <= 8) ? SwingConstants.RIGHT : SwingConstants.LEFT);
                setBorder(new EmptyBorder(0, 9, 0, 9));
                if (!selected) {
                    setBackground(Color.WHITE);
                    setForeground(INK);
                    String txt = str(value);
                    if (mc == 4 && value instanceof NumericCell nc && Double.isFinite(nc.raw()) && nc.raw() >= 25.0) {
                        setBackground(new Color(231, 246, 240));
                        setForeground(new Color(11, 112, 83));
                    } else if (mc == 5 && value instanceof NumericCell nc && Double.isFinite(nc.raw()) && Math.abs(nc.raw()) >= 0.05) {
                        setForeground(nc.raw() > 0 ? GREEN : RED_DANGER);
                    } else if (mc == 6 && value instanceof NumericCell nc && Double.isFinite(nc.raw()) && nc.raw() >= 55.0) {
                        setBackground(new Color(255, 241, 224));
                        setForeground(new Color(175, 82, 12));
                    } else if (mc == 9) {
                        if (txt.startsWith("❗")) { setForeground(RED_DANGER); setBackground(new Color(255, 234, 236)); }
                        else if (txt.startsWith("⚠")) { setForeground(new Color(175, 82, 12)); }
                        else if (txt.startsWith("★") || txt.startsWith("✓")) { setForeground(GREEN); }
                    }
                }
                return this;
            }
        });
        chipTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2 && chipTable.getSelectedRow() >= 0) {
                    String addr = str(chipModel.getValueAt(chipTable.convertRowIndexToModel(chipTable.getSelectedRow()), 11));
                    openDetailByAddress(addr);
                }
            }
        });

        // Configure bottom table: Position & Chip Anomaly Event Feed
        styleTable(anomalyTable);
        anomalyTable.setRowHeight(36);
        anomalyTable.setAutoCreateRowSorter(true);
        anomalyTable.getColumnModel().removeColumn(anomalyTable.getColumnModel().getColumn(6));
        anomalyTable.getColumnModel().getColumn(0).setPreferredWidth(135);
        anomalyTable.getColumnModel().getColumn(1).setPreferredWidth(90);
        anomalyTable.getColumnModel().getColumn(2).setPreferredWidth(145);
        anomalyTable.getColumnModel().getColumn(3).setPreferredWidth(120);
        anomalyTable.getColumnModel().getColumn(4).setPreferredWidth(430);
        anomalyTable.getColumnModel().getColumn(5).setPreferredWidth(125);

        anomalyTable.getColumnModel().getColumn(2).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int row, int col) {
                super.getTableCellRendererComponent(table, value, selected, focus, row, col);
                String t = str(value);
                setBorder(new EmptyBorder(0, 10, 0, 10));
                setFont(table.getFont().deriveFont(Font.BOLD));
                if (!selected) {
                    if (t.contains("减持") || t.contains("退出") || t.contains("派发") || t.contains("砸盘")
                        || t.contains("净流出") || t.contains("卖出") || t.contains("分仓") || t.contains("抽水")
                        || t.contains("骤减") || t.contains("减少")) {
                        setForeground(RED_DANGER);
                    } else if (t.contains("加仓") || t.contains("空降") || t.contains("吸筹")
                        || t.contains("净流入") || t.contains("买入") || t.contains("激增") || t.contains("增加")) {
                        setForeground(GREEN);
                    } else {
                        setForeground(INK);
                    }
                }
                return this;
            }
        });
        anomalyTable.getColumnModel().getColumn(5).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int row, int col) {
                super.getTableCellRendererComponent(table, value, selected, focus, row, col);
                String ref = str(value);
                String tag = PositionAnomalyMonitor.entityTag(ref, addressLabels);
                setText(tag.isEmpty() ? shortAddress(ref) : "[" + tag + "]");
                setToolTipText(ref);
                setBorder(new EmptyBorder(0, 10, 0, 10));
                return this;
            }
        });
        anomalyTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2 || anomalyTable.getSelectedRow() < 0) return;
                String ref = str(anomalyModel.getValueAt(anomalyTable.convertRowIndexToModel(anomalyTable.getSelectedRow()), 5));
                if (!ref.startsWith("0x")) return;
                String url = ref.length() == 66 ? "https://bscscan.com/tx/" + ref : "https://bscscan.com/address/" + ref;
                try { Desktop.getDesktop().browse(URI.create(url)); }
                catch (Exception ex) { anomalyStatus.setText("打开 BscScan 失败：" + ex.getMessage()); }
            }
        });

        JPanel topBox = new JPanel(new BorderLayout(0, 6));
        topBox.setOpaque(false);
        topBox.add(muted("重点项目筹码穿透（剥离 0x73d8 币安Alpha总仓、PancakeV4/UniV4 单例金库、黑洞与二线所热钱包，精准还原站内沉淀率与真实野生大户控盘率）"), BorderLayout.NORTH);
        topBox.add(new JScrollPane(chipTable), BorderLayout.CENTER);

        JPanel bottomBox = new JPanel(new BorderLayout(0, 6));
        bottomBox.setOpaque(false);
        bottomBox.add(muted("异动实时记录（含币安站内 0x73d8 区块级抢筹净流入/砸盘净流出、外部大户增减持、Dev减持、一拆多分仓及守护钱包变动 · 双击在 BscScan 查看）"), BorderLayout.NORTH);
        bottomBox.add(new JScrollPane(anomalyTable), BorderLayout.CENTER);

        JSplitPane verticalSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, topBox, bottomBox);
        verticalSplit.setDividerLocation(270);
        verticalSplit.setResizeWeight(0.42);
        verticalSplit.setBorder(null);

        JPanel mainCard = card(new BorderLayout(0, 10));
        mainCard.add(controls, BorderLayout.NORTH);
        mainCard.add(verticalSplit, BorderLayout.CENTER);
        mainCard.add(anomalyStatus, BorderLayout.SOUTH);
        return page("持仓与筹码异动", "币安Alpha总仓(0x73d8)净流向 + V4金库/CEX标签穿透 + 只读钱包守护", mainCard);
    }

    void loadWatchWallet() {
        try {
            if (!Files.exists(watchWalletFile)) return;
            String addr = Files.readString(watchWalletFile, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            if (addr.matches("0x[0-9a-f]{40}")) {
                savedWatchWallet = addr;
                SwingUtilities.invokeLater(() -> watchWalletInput.setText(addr));
                append("已恢复只读守护钱包地址：" + shortAddress(addr));
            }
        } catch (IOException ignored) {}
    }

    void saveWatchWallet() {
        String addr = watchWalletInput.getText().trim().toLowerCase(Locale.ROOT);
        if (!addr.matches("0x[0-9a-f]{40}")) {
            JOptionPane.showMessageDialog(this, "请输入有效的 42 位 BSC 钱包地址（0x 开头，仅公开地址，切勿输入私钥）。");
            return;
        }
        try {
            Files.createDirectories(watchWalletFile.getParent());
            Files.writeString(watchWalletFile, addr, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            savedWatchWallet = addr;
            anomalyStatus.setText("已保存只读守护钱包 " + shortAddress(addr) + "（使用免费公共节点即可读取余额变化，零私钥风险）。");
            anomalyWorker.submit(() -> runAnomalyCycle(false));
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this, "保存守护钱包失败：" + ex.getMessage());
        }
    }

    void openDetailByAddress(String rawAddress) {
        String address = rawAddress.toLowerCase(Locale.ROOT);
        Map<?, ?> token = lastTokens.get(address);
        if (token == null) { append("暂无该项目行情快照，请先刷新市场列表。"); return; }
        String rankStr = "—";
        for (int r = 0; r < tokenModel.getRowCount(); r++) {
            if (address.equalsIgnoreCase(str(tokenModel.getValueAt(r, 13)))) {
                rankStr = str(tokenModel.getValueAt(r, 0));
                break;
            }
        }
        String finalRank = rankStr;
        SwingUtilities.invokeLater(() -> {
            DetailFrame detail = detailWindows.computeIfAbsent(address, DetailFrame::new);
            detail.refresh(token, finalRank);
            detail.setVisible(true);
            detail.toFront();
            detail.requestFocus();
            detail.refreshPosition();
        });
    }

    void startAnomalyMonitoring() {
        if (anomalyTask != null && !anomalyTask.isCancelled()) return;
        anomalyTask = anomalyWorker.scheduleWithFixedDelay(() -> runAnomalyCycle(false), 2, 75, TimeUnit.SECONDS);
        anomalyStatus.setText("持仓与币安站内流向巡检已启动（每 75 秒实时读取 0x73d8 站内总仓变化、外部大户快照与守护钱包余额）。");
        append("持仓与币安Alpha站内流向监控已启动。");
    }

    void stopAnomalyMonitoring() {
        if (anomalyTask != null) anomalyTask.cancel(false);
        anomalyTask = null;
        anomalyStatus.setText("持仓与筹码自动巡检已停止。");
    }

    List<String> buildPriorityAnomalyContracts() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        set.addAll(favorites);
        set.addAll(customContracts);
        if (set.isEmpty() && !lastTokens.isEmpty()) {
            List<Map<?, ?>> activeTokens = new ArrayList<>(lastTokens.values());
            activeTokens.sort(Comparator.comparingDouble((Map<?, ?> m) -> num(m.get("volume24h"))).reversed());
            for (Map<?, ?> m : activeTokens) {
                String a = str(m.get("contractAddress")).toLowerCase(Locale.ROOT);
                if (a.matches("0x[0-9a-f]{40}")) set.add(a);
                if (set.size() >= 10) break;
            }
        }
        return new ArrayList<>(set);
    }

    void runAnomalyCycle(boolean manualTrigger) {
        try {
            if (lastTokens.isEmpty()) {
                poll();
            }
            List<String> priority = buildPriorityAnomalyContracts();
            double whalePct = ((Number) whalePctSpinner.getValue()).doubleValue();
            double whaleUsd = ((Number) whaleUsdSpinner.getValue()).doubleValue();
            String endpoint = new String(rpc.getPassword()).trim();
            if (endpoint.isEmpty()) endpoint = savedRpc;

            String guardWallet = savedWatchWallet;
            if (guardWallet.isEmpty() && trader != null) {
                guardWallet = trader.address().toLowerCase(Locale.ROOT);
            }

            SwingUtilities.invokeLater(() -> anomalyStatus.setText("正在读取 0x73d8 币安Alpha总仓链上实时余额并穿透核验外部大户筹码…"));

            List<PositionAnomalyMonitor.AnomalyEvent> found = new ArrayList<>();
            // 1. Block-level real-time Binance Alpha 2.0 Custody (0x73d8) flow check via eth_call
            found.addAll(anomalyMonitor.scanLiveBinanceAlphaCustody(endpoint, priority, lastTokens, whaleUsd));
            // 2. GoPlus Top-10 external whale & Dev sell-off check
            found.addAll(anomalyMonitor.inspectProjectChips(priority, lastTokens, whalePct));
            // 3. On-chain large transfer & 1-to-many wallet split scan
            if (validRpc(endpoint)) {
                found.addAll(anomalyMonitor.scanOnChainWhaleTransfers(endpoint, priority, lastTokens, whaleUsd));
            }
            // 4. Read-only watch-wallet guardian
            if (!guardWallet.isEmpty()) {
                found.addAll(anomalyMonitor.scanGuardedWallet(guardWallet, endpoint, priority, lastTokens));
            }

            List<PositionAnomalyMonitor.ChipSummary> summaries = new ArrayList<>(anomalyMonitor.summaries());
            summaries.sort(Comparator.comparingDouble(PositionAnomalyMonitor.ChipSummary::binanceAlphaPercent).reversed());

            String guardInfo = guardWallet.isEmpty() ? "未设守护钱包" : "守护钱包 " + shortAddress(guardWallet);
            String summaryMsg = "筹码与站内流向核验完成 · 覆盖 " + summaries.size() + " 个重点币 · 本轮异动 " + found.size() + " 条 · "
                + guardInfo + " · " + LocalTime.now().format(CLOCK);

            SwingUtilities.invokeLater(() -> {
                chipModel.setRowCount(0);
                for (PositionAnomalyMonitor.ChipSummary s : summaries) {
                    Map<?, ?> latestT = lastTokens.get(s.contractAddress());
                    double livePrice = latestT != null ? num(latestT.get("price")) : s.priceUsd();
                    String hCountStr = s.holderCount() > 0 ? String.format(Locale.ROOT, "%,d", s.holderCount()) : "—";
                    String hDeltaStr = s.holderCountDelta() == 0 ? "0" : String.format(Locale.ROOT, "%+,d", s.holderCountDelta());
                    String alphaStr = String.format(Locale.ROOT, "%.2f%%", s.binanceAlphaPercent());
                    String alphaDeltaStr = Math.abs(s.binanceAlphaDelta()) < 0.005 ? "0.00%" : String.format(Locale.ROOT, "%+.2f%%", s.binanceAlphaDelta());
                    String top10Str = String.format(Locale.ROOT, "%.2f%%", s.top10RealPercent());
                    String topDeltaStr = Math.abs(s.top10RealDelta()) < 0.005 ? "0.00%" : String.format(Locale.ROOT, "%+.2f%%", s.top10RealDelta());
                    String devStr = String.format(Locale.ROOT, "%.2f%%", s.creatorPercent());
                    chipModel.addRow(new Object[]{
                        s.symbol(),
                        new NumericCell(livePrice > 0 ? livePrice : Double.NaN, priceText(livePrice)),
                        new NumericCell(s.holderCount() > 0 ? s.holderCount() : Double.NaN, hCountStr),
                        new NumericCell(s.holderCountDelta(), hDeltaStr),
                        new NumericCell(s.binanceAlphaPercent(), alphaStr),
                        new NumericCell(s.binanceAlphaDelta(), alphaDeltaStr),
                        new NumericCell(s.top10RealPercent(), top10Str),
                        new NumericCell(s.top10RealDelta(), topDeltaStr),
                        new NumericCell(s.creatorPercent(), devStr),
                        s.statusText(),
                        s.checkedTime(),
                        s.contractAddress()
                    });
                }
                for (PositionAnomalyMonitor.AnomalyEvent ev : found) {
                    pushAnomalyEventToUi(ev);
                }
                anomalyStatus.setText(summaryMsg);
            });
            if (manualTrigger && found.isEmpty()) {
                append("手动筹码巡检完成：已更新 " + summaries.size() + " 个项目的币安站内占比与外部控盘率，暂未发现超阈值异动。");
            }
        } catch (Exception ex) {
            SwingUtilities.invokeLater(() -> anomalyStatus.setText("筹码巡检异常：" + ex.getMessage()));
        }
    }

    void pushAnomalyEventToUi(PositionAnomalyMonitor.AnomalyEvent ev) {
        long nowMs = System.currentTimeMillis();
        recentAnomaliesWindow.addLast(new TimedAnomaly(nowMs, ev));
        while (!recentAnomaliesWindow.isEmpty() && nowMs - recentAnomaliesWindow.peekFirst().atMs() > 3600_000L) {
            recentAnomaliesWindow.pollFirst();
        }
        anomalyModel.insertRow(0, new Object[]{
            ev.time(), ev.symbol(), ev.category(), ev.magnitude(), ev.detail(), ev.refTarget(), ev.contractAddress()
        });
        Map<?, ?> t = lastTokens.get(ev.contractAddress());
        double curPrice = t != null ? num(t.get("price")) : Double.NaN;
        alertModel.insertRow(0, new Object[]{
            ev.time(), ev.symbol(), ev.category(), new NumericCell(0, ev.magnitude()),
            ev.detail(), new NumericCell(curPrice, priceText(curPrice)), ev.contractAddress()
        });
        append("【持仓异动】" + ev.symbol() + " · " + ev.category() + "（" + ev.magnitude() + "）：" + ev.detail());
        notifySystem("持仓异动 · " + ev.symbol(), ev.category() + " · " + ev.detail());

        MobilePushNotifier.FuturesAlertRules rules = futuresAlertRules;
        String barkUrl = savedBarkEndpoint;
        if (rules.enabled() && rules.forwardOnChainAnomalies() && barkUrl != null && !barkUrl.isEmpty()) {
            xPostWorker.submit(() -> {
                try {
                    String jump = mobilePush.targetJumpUrl("", rules);
                    mobilePush.sendBarkRaw(
                        barkUrl,
                        "◈ BSC 筹码异动｜$" + ev.symbol(),
                        ev.category() + " · " + ev.magnitude(),
                        ev.detail(),
                        jump,
                        rules
                    );
                } catch (Exception ignored) {}
            });
        }
    }

    JPanel buildTrackerPage() {
        JPanel controls = new JPanel();
        controls.setOpaque(false);
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));
        JPanel addressRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 3));
        addressRow.setOpaque(false);
        JButton add = new JButton("添加地址"), editNoteBtn = new JButton("设置备注"),
            importMmBtn = new JButton("一键导入Alpha做市商"), remove = new JButton("删除所选"), copyAddress = new JButton("复制地址"),
            refresh = new JButton("刷新成交"), startTracking = new JButton("开始追踪"), stopTracking = new JButton("停止追踪"),
            copyToken = new JButton("复制选中代币合约"), addWatch = new JButton("选中代币加入自选");
        for (JButton button : List.of(add, editNoteBtn, importMmBtn, remove, copyAddress, refresh, startTracking, stopTracking, copyToken, addWatch))
            styleButton(button, button == startTracking);
        addressRow.add(new JLabel("BSC 钱包地址"));
        addressRow.add(trackedInput);
        addressRow.add(add);
        addressRow.add(editNoteBtn);
        addressRow.add(importMmBtn);
        addressRow.add(remove);
        addressRow.add(copyAddress);

        JPanel keyRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 3));
        keyRow.setOpaque(false);
        keyRow.add(refresh);
        keyRow.add(startTracking);
        keyRow.add(stopTracking);
        keyRow.add(copyToken);
        keyRow.add(addWatch);
        controls.add(addressRow);
        controls.add(keyRow);

        add.addActionListener(e -> addTrackedAddress());
        editNoteBtn.addActionListener(e -> editTrackedAddressNote());
        importMmBtn.addActionListener(e -> importPresetMarketMakers());
        remove.addActionListener(e -> removeTrackedAddress());
        copyAddress.addActionListener(e -> {
            String selected = trackedList.getSelectedValue();
            if (selected == null) { trackerStatus.setText("请先在左侧选中一个追踪地址。"); return; }
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(selected), null);
            trackerStatus.setText("已复制完整钱包地址 " + shortAddress(selected));
        });
        copyToken.addActionListener(e -> {
            int sel = trackerTable.getSelectedRow();
            if (sel < 0) { trackerStatus.setText("请先在右侧成交表中选中一条记录。"); return; }
            int modelRow = trackerTable.convertRowIndexToModel(sel);
            String tokenAddr = str(trackerModel.getValueAt(modelRow, 8));
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(tokenAddr), null);
            trackerStatus.setText("已复制代币合约地址 " + tokenAddr);
        });
        addWatch.addActionListener(e -> {
            int sel = trackerTable.getSelectedRow();
            if (sel < 0) { trackerStatus.setText("请先在右侧成交表中选中一条记录。"); return; }
            int modelRow = trackerTable.convertRowIndexToModel(sel);
            String tokenAddr = str(trackerModel.getValueAt(modelRow, 8)).toLowerCase(Locale.ROOT);
            String sym = str(trackerModel.getValueAt(modelRow, 3));
            if (!tokenAddr.matches("0x[0-9a-f]{40}")) return;
            if (customContracts.contains(tokenAddr)) { trackerStatus.setText(sym + " 已在自选合约列表中。"); return; }
            if (customContracts.size() >= MAX_CUSTOM_CONTRACTS) { trackerStatus.setText("自选合约已达 " + MAX_CUSTOM_CONTRACTS + " 个上限。"); return; }
            customContracts.add(tokenAddr);
            try {
                saveCustomContracts();
                worker.submit(this::poll);
                trackerStatus.setText("已将 " + sym + " (" + shortAddress(tokenAddr) + ") 加入自选监控！");
            } catch (IOException ex) {
                customContracts.remove(tokenAddr);
                trackerStatus.setText("保存自选失败：" + ex.getMessage());
            }
        });
        refresh.addActionListener(e -> requestTrackerRefresh());
        startTracking.addActionListener(e -> startAddressTracking());
        stopTracking.addActionListener(e -> stopAddressTracking());

        trackedList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        trackedList.setFont(new Font("SansSerif", Font.PLAIN, 13));
        trackedList.setFixedCellHeight(34);
        trackedList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean selected, boolean focus) {
                super.getListCellRendererComponent(list, value, index, selected, focus);
                String full = str(value);
                setText(displayTrackedWallet(full));
                setToolTipText(full);
                setBorder(new EmptyBorder(0, 9, 0, 9));
                return this;
            }
        });
        JScrollPane addressScroll = new JScrollPane(trackedList);
        addressScroll.setPreferredSize(new Dimension(250, 0));

        styleTable(trackerTable);
        trackerTable.setRowHeight(35);
        trackerTable.setAutoCreateRowSorter(true);
        trackerTable.getColumnModel().removeColumn(trackerTable.getColumnModel().getColumn(8));
        trackerTable.getColumnModel().getColumn(1).setPreferredWidth(145);
        trackerTable.getColumnModel().getColumn(2).setPreferredWidth(155);
        trackerTable.getColumnModel().getColumn(7).setPreferredWidth(115);

        trackerTable.getColumnModel().getColumn(2).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int row, int column) {
                super.getTableCellRendererComponent(table, value, selected, focus, row, column);
                String text = str(value);
                setBorder(new EmptyBorder(0, 10, 0, 10));
                if (!selected) {
                    if (text.contains("买入")) setForeground(GREEN);
                    else if (text.contains("卖出")) setForeground(RED_DANGER);
                    else setForeground(MUTED);
                }
                return this;
            }
        });
        trackerTable.getColumnModel().getColumn(7).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int row, int column) {
                super.getTableCellRendererComponent(table, value, selected, focus, row, column);
                String hash = str(value);
                setText(shortAddress(hash));
                setToolTipText(hash);
                setBorder(new EmptyBorder(0, 10, 0, 10));
                return this;
            }
        });
        trackerTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2 || trackerTable.getSelectedRow() < 0) return;
                String hash = str(trackerModel.getValueAt(trackerTable.convertRowIndexToModel(trackerTable.getSelectedRow()), 7));
                try { Desktop.getDesktop().browse(URI.create("https://bscscan.com/tx/" + hash)); }
                catch (Exception ex) { trackerStatus.setText("打开交易详情失败：" + ex.getMessage()); }
            }
        });

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, addressScroll, new JScrollPane(trackerTable));
        split.setDividerLocation(250);
        split.setResizeWeight(0);
        JPanel card = card(new BorderLayout(0, 10));
        card.add(controls, BorderLayout.NORTH);
        card.add(split, BorderLayout.CENTER);
        JPanel notes = new JPanel();
        notes.setOpaque(false);
        notes.setLayout(new BoxLayout(notes, BoxLayout.Y_AXIS));
        notes.add(trackerStatus);
        notes.add(muted("支持中文备注标签、一键导入跨币高频做市商、原生 BNB 与 PancakeV4/UniV4 识别，以及 ≥2 个追踪钱包 15 分钟内同币共振买入告警。"));
        card.add(notes, BorderLayout.SOUTH);
        return page("地址追踪", "聪明钱与做市商批量追踪 · 支持地址备注与多地址共振买入提醒", card);
    }

    String displayTrackedWallet(String fullAddress) {
        String label = PositionAnomalyMonitor.entityTag(fullAddress, addressLabels);
        return label.isEmpty() ? shortAddress(fullAddress) : "[" + label + "] " + shortAddress(fullAddress);
    }

    void loadAddressLabels() {
        try {
            if (!Files.exists(addressLabelsFile)) return;
            for (String line : Files.readAllLines(addressLabelsFile, StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", 2);
                if (p.length == 2 && p[0].matches("0x[0-9a-f]{40}") && !p[1].isBlank()) {
                    addressLabels.put(p[0], p[1].trim());
                }
            }
        } catch (IOException ignored) {}
    }

    void saveAddressLabels() throws IOException {
        Files.createDirectories(addressLabelsFile.getParent());
        List<String> lines = new ArrayList<>();
        addressLabels.forEach((k, v) -> {
            if (!v.isBlank()) lines.add(k + "\t" + v.replace('\t', ' ').replace('\n', ' '));
        });
        Collections.sort(lines);
        Files.write(addressLabelsFile, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    void editTrackedAddressNote() {
        String selected = trackedList.getSelectedValue();
        if (selected == null) { JOptionPane.showMessageDialog(this, "请先在左侧列表选中一个要备注的地址。"); return; }
        String current = addressLabels.getOrDefault(selected, PositionAnomalyMonitor.KNOWN_ENTITY_LABELS.getOrDefault(selected, ""));
        String input = JOptionPane.showInputDialog(this, "为地址 " + shortAddress(selected) + " 设置中文备注（留空清除自定义备注）：", current);
        if (input == null) return;
        String trimmed = input.trim();
        if (trimmed.isEmpty()) addressLabels.remove(selected);
        else addressLabels.put(selected, trimmed);
        try {
            saveAddressLabels();
            trackedList.repaint();
            trackerStatus.setText("已更新地址备注：" + displayTrackedWallet(selected));
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this, "保存地址备注失败：" + ex.getMessage());
        }
    }

    void importPresetMarketMakers() {
        String mm = PositionAnomalyMonitor.ALPHA_CROSS_MM;
        if (trackedAddresses.contains(mm)) {
            addressLabels.putIfAbsent(mm, "Alpha跨币做市商");
            trackedList.repaint();
            trackerStatus.setText("Alpha跨币做市商 (" + shortAddress(mm) + ") 已在追踪列表中。");
            return;
        }
        if (trackedAddresses.size() >= MAX_TRACKED_ADDRESSES) {
            JOptionPane.showMessageDialog(this, "追踪地址已达 " + MAX_TRACKED_ADDRESSES + " 个上限。");
            return;
        }
        trackedAddresses.add(mm);
        addressLabels.putIfAbsent(mm, "Alpha跨币做市商");
        try {
            saveAddressSet(trackedFile, trackedAddresses);
            saveAddressLabels();
            refreshTrackedAddressView();
            trackerStatus.setText("已导入 [Alpha跨币做市商] " + shortAddress(mm) + "（在近期多个涨幅榜前十代币中持仓活跃）。");
        } catch (IOException ex) {
            trackedAddresses.remove(mm);
            JOptionPane.showMessageDialog(this, "导入失败：" + ex.getMessage());
        }
    }

    void refreshTrackedAddressView() {
        trackedListModel.clear();
        List<String> sorted = new ArrayList<>(trackedAddresses);
        Collections.sort(sorted);
        for (String address : sorted) trackedListModel.addElement(address);
    }

    void addTrackedAddress() {
        String address = trackedInput.getText().trim().toLowerCase(Locale.ROOT);
        if (!address.matches("0x[0-9a-f]{40}")) { JOptionPane.showMessageDialog(this, "BSC 钱包地址格式无效。"); return; }
        if (trackedAddresses.contains(address)) { trackerStatus.setText("这个地址已在追踪列表中。"); return; }
        if (trackedAddresses.size() >= MAX_TRACKED_ADDRESSES) { JOptionPane.showMessageDialog(this, "最多追踪 " + MAX_TRACKED_ADDRESSES + " 个地址。"); return; }
        trackedAddresses.add(address);
        try {
            saveAddressSet(trackedFile, trackedAddresses);
            refreshTrackedAddressView();
            trackedInput.setText("");
            trackerStatus.setText("已添加 " + shortAddress(address) + "。点击刷新成交或开始追踪。");
        } catch (IOException ex) {
            trackedAddresses.remove(address);
            JOptionPane.showMessageDialog(this, "保存追踪地址失败：" + ex.getMessage());
        }
    }

    void removeTrackedAddress() {
        String address = trackedList.getSelectedValue();
        if (address == null) { JOptionPane.showMessageDialog(this, "先选中要删除的地址。"); return; }
        trackedAddresses.remove(address);
        rpcAddressTracker.remove(address);
        try {
            saveAddressSet(trackedFile, trackedAddresses);
            refreshTrackedAddressView();
            trackerStatus.setText("已删除追踪地址 " + shortAddress(address));
        } catch (IOException ex) {
            trackedAddresses.add(address);
            JOptionPane.showMessageDialog(this, "删除追踪地址失败：" + ex.getMessage());
        }
    }

    boolean readyToTrack() {
        if (trackedAddresses.isEmpty()) { trackerStatus.setText("请先添加要追踪的 BSC 钱包地址。"); return false; }
        String endpoint = new String(rpc.getPassword()).trim();
        if (endpoint.isEmpty()) endpoint = savedRpc;
        if (!validRpc(endpoint)) { trackerStatus.setText("请先在“交易与钱包”填写 BSC HTTPS/WSS 节点，并保存或连接。"); return false; }
        rememberRpc(endpoint);
        return true;
    }

    void rememberApiKey(String key) {
        if (!key.matches("[A-Za-z0-9_-]{8,256}")) throw new IllegalArgumentException("Etherscan API Key 格式无效。");
        holderApiKey = key;
        marketWorker.submit(() -> {
            try { WalletVault.saveApiKey(key); }
            catch (Exception ex) { append("Etherscan Key 保存到" + WalletVault.storageDisplayName() + "失败：" + ex.getMessage()); }
        });
    }

    void restoreApiKey() {
        marketWorker.submit(() -> {
            try {
                if (!WalletVault.hasApiKey()) return;
                String key = WalletVault.loadApiKey();
                if (holderApiKey.isEmpty()) holderApiKey = key;
            } catch (Exception ex) { append("读取 Etherscan Key 失败：" + ex.getMessage()); }
        });
    }

    void requestTrackerRefresh() {
        if (readyToTrack()) trackerWorker.submit(this::pollTrackedAddresses);
    }

    void startAddressTracking() {
        if (!readyToTrack()) return;
        if (trackerTask != null && !trackerTask.isCancelled()) return;
        trackerTask = trackerWorker.scheduleWithFixedDelay(this::pollTrackedAddresses, 0, 50, TimeUnit.SECONDS);
        trackerStatus.setText("地址追踪已启动（合并扫描），每 50 秒自动刷新。首次刷新建立告警基准。");
    }

    void stopAddressTracking() {
        if (trackerTask != null) trackerTask.cancel(false);
        trackerTask = null;
        trackerStatus.setText("地址追踪已停止。已有成交列表仍可查看。");
    }

    void pollTrackedAddresses() {
        List<AddressTracker.Trade> all = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int refreshed = 0;
        boolean incomplete = false;
        String endpoint = new String(rpc.getPassword()).trim();
        if (endpoint.isEmpty()) endpoint = savedRpc;
        List<String> wallets = new ArrayList<>(trackedAddresses);
        Collections.sort(wallets);
        if (wallets.isEmpty()) return;

        try {
            rpcAddressTracker.ensureOpen(endpoint);
            Map<String, AddressTracker.Result> batchResults = rpcAddressTracker.fetchAll(wallets);
            for (String wallet : wallets) {
                AddressTracker.Result result = batchResults.get(wallet);
                if (result == null) continue;
                all.addAll(result.trades());
                refreshed++;
                if (result.pageFull()) warnings.add(shortAddress(wallet) + " 跨度较大，仅保留最近区块记录");
                if (!result.note().isEmpty()) {
                    incomplete = true;
                    warnings.add(shortAddress(wallet) + " 部分扫描，下轮续扫：" + result.note().replace(endpoint, "[节点地址]"));
                }
            }
        } catch (Exception ex) {
            failures.add(ChainTrader.safeError(ex, endpoint));
        }

        if (refreshed == 0 && !failures.isEmpty()) {
            String message = "追踪刷新失败：" + String.join("；", failures);
            SwingUtilities.invokeLater(() -> trackerStatus.setText(message));
            return;
        }
        all.sort(Comparator.comparingLong(AddressTracker.Trade::timestamp).reversed());
        long nowSec = System.currentTimeMillis() / 1000L;
        Map<String, Set<String>> recentBuyWalletsByToken = new HashMap<>();
        Map<String, String> tokenSymMap = new HashMap<>();
        for (AddressTracker.Trade trade : all) {
            if (!trade.kind().startsWith("疑似")) continue;
            if (trade.kind().contains("买入") && nowSec - trade.timestamp() <= 900) {
                recentBuyWalletsByToken.computeIfAbsent(trade.tokenAddress(), k -> new LinkedHashSet<>()).add(trade.wallet());
                tokenSymMap.putIfAbsent(trade.tokenAddress(), trade.token());
            }
            String id = trade.wallet() + ":" + trade.hash() + ":" + trade.tokenAddress();
            if (seenTrackedTrades.add(id) && trackerBaselineReady) {
                String msg = displayTrackedWallet(trade.wallet()) + " " + trade.kind() + " " + trade.token() + " "
                    + compactAmount(trade.amount()) + (trade.quote().isEmpty() ? "" : "（" + compactAmount(trade.quoteAmount()) + " " + trade.quote() + "）");
                append("地址追踪异动：" + msg + "；哈希 " + shortAddress(trade.hash()));
                notifySystem("地址追踪成交", msg);
            }
        }
        // Check Multi-Wallet Buy Resonance (>= 2 tracked wallets buying same token within 15 min)
        for (var entry : recentBuyWalletsByToken.entrySet()) {
            if (entry.getValue().size() >= 2) {
                String rKey = entry.getKey() + ":" + (nowSec / 900);
                if (seenResonanceKeys.add(rKey)) {
                    String sym = tokenSymMap.getOrDefault(entry.getKey(), shortAddress(entry.getKey()));
                    List<String> names = new ArrayList<>();
                    for (String w : entry.getValue()) names.add(displayTrackedWallet(w));
                    String timeStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    PositionAnomalyMonitor.AnomalyEvent rev = new PositionAnomalyMonitor.AnomalyEvent(
                        timeStr, sym, entry.getKey(), "⚡聪明钱共振买入",
                        entry.getValue().size() + " 个追踪地址",
                        "15 分钟内 " + entry.getValue().size() + " 个追踪地址同向买入 " + sym + "：" + String.join("、", names),
                        entry.getKey()
                    );
                    anomalyMonitor.persistEvent(rev);
                    SwingUtilities.invokeLater(() -> pushAnomalyEventToUi(rev));
                }
            }
        }
        if (failures.isEmpty() && !incomplete) trackerBaselineReady = true;
        String statusText = "已合并刷新 " + refreshed + "/" + wallets.size() + " 个地址 · 识别到 " + all.size() + " 条记录 · " + LocalTime.now().format(CLOCK)
            + (rpcAddressTracker.usingReceiptFallback() ? " · 区块收据模式（已启用共享缓存）" : " · 批量日志模式")
            + (warnings.isEmpty() ? "" : " · " + String.join("；", warnings))
            + (failures.isEmpty() ? "" : " · 失败：" + String.join("；", failures));
        SwingUtilities.invokeLater(() -> {
            trackerModel.setRowCount(0);
            for (AddressTracker.Trade trade : all) {
                trackerModel.addRow(new Object[]{
                    LocalDateTime.ofInstant(Instant.ofEpochSecond(trade.timestamp()), ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")),
                    displayTrackedWallet(trade.wallet()),
                    trade.kind(),
                    trade.token(),
                    compactAmount(trade.amount()),
                    trade.quote().isEmpty() ? "—" : trade.quote(),
                    trade.quote().isEmpty() ? "—" : compactAmount(trade.quoteAmount()),
                    trade.hash(),
                    trade.tokenAddress()
                });
            }
            trackerStatus.setText(statusText);
        });
    }

    static String compactAmount(BigDecimal amount) {
        if (amount.signum() == 0) return "0";
        if (amount.abs().compareTo(new BigDecimal("0.00000001")) < 0) return amount.round(new java.math.MathContext(3)).toEngineeringString();
        return amount.setScale(Math.min(8, Math.max(0, amount.scale())), RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    JPanel card(LayoutManager layout) {
        JPanel panel = new JPanel(layout);
        panel.setBackground(Color.WHITE);
        panel.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE), new EmptyBorder(14, 16, 14, 16)));
        return panel;
    }

    JLabel muted(String value) {
        JLabel label = new JLabel(value);
        label.setForeground(MUTED);
        label.setFont(new Font("SansSerif", Font.PLAIN, 12));
        return label;
    }

    JPanel page(String title, String subtitle, JComponent... content) {
        JPanel page = new JPanel(new BorderLayout(0, 16));
        page.setOpaque(false);
        page.setBorder(new EmptyBorder(24, 24, 18, 24));
        JPanel heading = new JPanel();
        heading.setOpaque(false);
        heading.setLayout(new BoxLayout(heading, BoxLayout.Y_AXIS));
        JLabel h = new JLabel(title);
        h.setFont(new Font("SansSerif", Font.BOLD, 27));
        h.setForeground(INK);
        heading.add(h);
        heading.add(Box.createVerticalStrut(4));
        heading.add(muted(subtitle));
        page.add(heading, BorderLayout.NORTH);
        if (content.length == 1) page.add(content[0], BorderLayout.CENTER);
        else {
            JPanel body = new JPanel(new BorderLayout(0, 12));
            body.setOpaque(false);
            body.add(content[0], BorderLayout.NORTH);
            body.add(content[1], BorderLayout.CENTER);
            if (content.length > 2) body.add(content[2], BorderLayout.SOUTH);
            page.add(body, BorderLayout.CENTER);
        }
        return page;
    }

    JButton navButton(String title, String target) {
        JButton button = new JButton(title);
        button.setAlignmentX(Component.LEFT_ALIGNMENT);
        button.setMaximumSize(new Dimension(176, 42));
        button.setHorizontalAlignment(SwingConstants.LEFT);
        button.setBorder(new EmptyBorder(9, 13, 9, 10));
        button.setFocusPainted(false);
        button.setContentAreaFilled(true);
        button.setOpaque(true);
        button.setFont(new Font("SansSerif", Font.PLAIN, 14));
        button.setForeground(INK);
        button.setBackground(navButtons.isEmpty() ? Color.WHITE : SIDEBAR);
        navButtons.add(button);
        button.addActionListener(e -> {
            pageLayout.show(pages, target);
            for (JButton other : navButtons) other.setBackground(other == button ? Color.WHITE : SIDEBAR);
            if ("futures".equals(target) && futuresRowMap.isEmpty() && (futuresTask == null || futuresTask.isCancelled())) {
                futuresWorker.submit(() -> runFuturesRefresh(true));
            } else if ("xpost".equals(target) && currentXDraft == null) {
                xPostWorker.submit(() -> generateHourlyPreview(false));
            }
        });
        return button;
    }

    void styleButton(JButton button, boolean primary) {
        button.setFocusPainted(false);
        button.setFont(new Font("SansSerif", Font.BOLD, 12));
        button.setBackground(primary ? GREEN : new Color(239, 242, 239));
        button.setForeground(primary ? Color.WHITE : INK);
        button.setOpaque(true);
        button.setBorder(new EmptyBorder(8, 12, 8, 12));
    }

    void styleDangerButton(JButton button) {
        button.setFocusPainted(false);
        button.setFont(new Font("SansSerif", Font.BOLD, 12));
        button.setBackground(RED_DANGER);
        button.setForeground(Color.WHITE);
        button.setOpaque(true);
        button.setBorder(new EmptyBorder(8, 12, 8, 12));
    }

    void styleTable(JTable table) {
        table.setFont(new Font("SansSerif", Font.PLAIN, 13));
        table.setForeground(INK);
        table.setBackground(Color.WHITE);
        table.setRowHeight(42);
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 1));
        table.setSelectionBackground(new Color(222, 241, 235));
        table.setSelectionForeground(INK);
        table.getTableHeader().setPreferredSize(new Dimension(0, 42));
        table.getTableHeader().setFont(new Font("SansSerif", Font.BOLD, 12));
        table.getTableHeader().setBackground(new Color(250, 251, 249));
        table.getTableHeader().setForeground(MUTED);
        DefaultTableCellRenderer header = new DefaultTableCellRenderer();
        header.setBackground(new Color(250, 251, 249));
        header.setForeground(MUTED);
        header.setFont(new Font("SansSerif", Font.BOLD, 12));
        header.setBorder(new EmptyBorder(0, 10, 0, 10));
        table.getTableHeader().setDefaultRenderer(header);
    }

    void configureTokenTable(JTable table) {
        table.setRowSorter(numericSorter(tokenModel, 0, 2, 3, 4, 5, 6, 7, 8, 9, 10));
        table.setDefaultRenderer(Object.class, new TokenColorRenderer());
        table.getColumnModel().removeColumn(table.getColumnModel().getColumn(13));
        styleTable(table);
        int[] widths = {52, 122, 102, 84, 84, 88, 98, 76, 96, 96, 78, 100, 112};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        table.getRowSorter().setSortKeys(List.of(new RowSorter.SortKey(0, SortOrder.ASCENDING)));
        table.setFillsViewportHeight(true);
        table.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { if (e.getClickCount() == 2) openSelectedDetail(table); }
        });
    }

    JPanel footer() {
        JPanel footer = new JPanel(new BorderLayout());
        footer.setBackground(Color.WHITE);
        footer.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, LINE), new EmptyBorder(10, 20, 10, 20)));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 20, 0));
        left.setOpaque(false);
        for (JLabel label : List.of(btcLabel, ethLabel, solLabel)) {
            label.setFont(new Font("SansSerif", Font.BOLD, 12));
            label.setForeground(INK);
            left.add(label);
        }
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 18, 0));
        right.setOpaque(false);
        for (JLabel label : List.of(bnbLabel, usdtLabel, status)) {
            label.setFont(new Font("SansSerif", Font.PLAIN, 12));
            label.setForeground(MUTED);
            right.add(label);
        }
        footer.add(left, BorderLayout.WEST);
        footer.add(right, BorderLayout.EAST);
        return footer;
    }

    JPanel tradePanel() {
        JPanel panel = new JPanel();
        panel.setBackground(Color.WHITE);
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));

        JPanel node = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));
        node.setOpaque(false);
        JButton testNode = new JButton("测试链上节点");
        node.add(new JLabel("BSC RPC（WSS / HTTPS）："));
        node.add(rpc);
        node.add(testNode);
        node.add(muted("自动保存到" + WalletVault.storageDisplayName()));
        panel.add(node);
        rpc.addFocusListener(new java.awt.event.FocusAdapter() { @Override public void focusLost(java.awt.event.FocusEvent e) { rememberRpc(); } });

        JPanel walletLine = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));
        walletLine.setOpaque(false);
        JButton save = new JButton("导入私钥到本机安全库"), unlock = new JButton("连接钱包"), lock = new JButton("断开钱包");
        walletLine.add(save);
        walletLine.add(unlock);
        walletLine.add(lock);
        walletLine.add(walletState);
        panel.add(walletLine);

        JPanel risk = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));
        risk.setOpaque(false);
        addField(risk, "单次买入 USDT", buyAmount);
        addField(risk, "每日上限 USDT", dayLimit);
        addField(risk, "最大滑点 %", slippage);
        addField(risk, "最高允许买卖税 %", maxTaxSpinner);
        blockMintableBox.setOpaque(false);
        risk.add(blockMintableBox);
        panel.add(risk);

        JPanel quotaRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 6));
        quotaRow.setOpaque(false);
        quotaLabel.setFont(new Font("SansSerif", Font.BOLD, 13));
        quotaLabel.setForeground(INK);
        JButton refreshReceiptsBtn = new JButton("刷新待确认回执"), resetQuotaBtn = new JButton("重置今日内存额度");
        styleButton(refreshReceiptsBtn, false);
        styleButton(resetQuotaBtn, false);
        quotaRow.add(quotaLabel);
        quotaRow.add(refreshReceiptsBtn);
        quotaRow.add(resetQuotaBtn);
        panel.add(quotaRow);

        JPanel action = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));
        action.setOpaque(false);
        JButton preview = new JButton("预览所选项目链上报价与往返损耗（不下单）");
        JButton haltTrade = new JButton("■ 紧急停止交易");
        live.setOpaque(false);
        action.add(preview);
        action.add(live);
        action.add(haltTrade);
        panel.add(action);

        for (JButton button : List.of(testNode, save, unlock, lock, preview)) styleButton(button, button == unlock);
        styleDangerButton(haltTrade);

        JTextArea text = new JTextArea(
            "• 区间风控：只有跌幅处于 [跌幅门槛% ~ 最大跌幅%] 之间、未发生撤池骤降，且开启监控与真实自动买入后才尝试下单。\n" +
            "• 安全与路由保护：下单前实时核验 GoPlus 蜜罐/禁卖/买卖税率；检测到转账税代币时自动禁用 V3（仅走支持扣税的 V2 路由），并检查链上反向卖出路径与往返损耗（≤25%）。\n" +
            "• 回执结算与额度退回：广播前失败或链上回执 Revert（status=0x0）会自动退回今日 USDT 额度；支持追踪授权哈希、成交哈希与实际到账代币数量。\n" +
            "• 私钥与节点安全存储在 " + WalletVault.storageDisplayName() + "（全程不出本机）；交易账本文件：" + tradeFile
        );
        text.setEditable(false);
        text.setOpaque(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setBorder(new EmptyBorder(10, 6, 4, 6));
        panel.add(text);

        save.addActionListener(e -> saveWallet());
        unlock.addActionListener(e -> unlockWallet());
        lock.addActionListener(e -> lockWallet());
        haltTrade.addActionListener(e -> emergencyStop());
        refreshReceiptsBtn.addActionListener(e -> marketWorker.submit(this::pollPendingSwaps));
        resetQuotaBtn.addActionListener(e -> {
            if (JOptionPane.showConfirmDialog(this, "确认将本次运行的今日已用额度计数清零（不影响链上真实余额）？", "重置今日额度", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                synchronized (this) { spentToday = 0; traded.clear(); }
                updateQuotaLabel();
                append("已手动重置今日已用额度与每日单币尝试限制。");
            }
        });
        testNode.addActionListener(e -> {
            String endpoint = new String(rpc.getPassword()).trim();
            if (endpoint.isEmpty()) { JOptionPane.showMessageDialog(this, "请先填写 BSC 节点地址。"); return; }
            worker.submit(() -> {
                try {
                    var chain = ChainTrader.testNode(endpoint);
                    if (chain.intValue() == 56) rememberRpc(endpoint);
                    append("链上节点测试：chainId=" + chain + (chain.intValue() == 56 ? "，BSC 主网连接正常。" : "，不是 BSC 主网，不能交易。"));
                } catch (Exception ex) { append("链上节点测试失败：" + ChainTrader.safeError(ex, endpoint)); }
            });
        });
        preview.addActionListener(e -> previewSelected());
        live.addActionListener(e -> {
            if (live.isSelected()) {
                if (trader == null) {
                    JOptionPane.showMessageDialog(this, "请先连接钱包并确认 BSC 节点连接成功。");
                    live.setSelected(false);
                    return;
                }
                if (JOptionPane.showConfirmDialog(this, "真实自动买入将使用钱包中的 USDT，且链上交易不可撤销。确认启用？", "启用真实交易", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
                    live.setSelected(false);
                    return;
                }
            }
            autoBuyEnabled = live.isSelected();
        });
        return panel;
    }

    void updateQuotaLabel() {
        double limit = ((Number) dayLimit.getValue()).doubleValue();
        double used;
        synchronized (this) { used = Math.max(0, spentToday); }
        int pendingCount = pendingSwaps.size();
        SwingUtilities.invokeLater(() -> quotaLabel.setText(
            String.format(Locale.ROOT, "今日已用额度：$%.2f / $%.2f%s", used, limit,
                pendingCount > 0 ? "（待确认回执 " + pendingCount + " 笔）" : "")
        ));
    }

    void saveWallet() {
        JPasswordField keyField = new JPasswordField(48);
        JPanel form = new JPanel(new BorderLayout(0, 8));
        form.add(new JLabel("BSC 私钥（只在本机输入，将加密保存到 " + WalletVault.storageDisplayName() + "）"), BorderLayout.NORTH);
        form.add(keyField, BorderLayout.CENTER);
        if (JOptionPane.showConfirmDialog(this, form, "导入钱包", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        char[] key = keyField.getPassword();
        keyField.setText("");
        lockWallet();
        worker.submit(() -> {
            try {
                WalletVault.save(key);
                append("私钥已保存到 " + WalletVault.storageDisplayName() + "。下次启动可自动连接。");
                if (validRpc(new String(rpc.getPassword()).trim())) SwingUtilities.invokeLater(this::unlockWallet);
            } catch (Exception ex) { append("保存钱包失败：" + ex.getMessage()); }
            finally { Arrays.fill(key, '\0'); }
        });
    }

    void unlockWallet() {
        String endpoint = new String(rpc.getPassword()).trim();
        if (endpoint.isEmpty()) { JOptionPane.showMessageDialog(this, "请先填写 BSC RPC 节点。"); return; }
        if (!validRpc(endpoint)) { JOptionPane.showMessageDialog(this, "RPC 地址须以 wss:// 或 https:// 开头，且包含有效主机名。"); return; }
        rememberRpc(endpoint);
        lockWallet();
        long generation = walletGeneration;
        worker.submit(() -> {
            char[] key = null;
            try {
                key = WalletVault.unlock();
                ChainTrader connected = new ChainTrader(endpoint, key);
                if (generation != walletGeneration) { connected.close(); return; }
                trader = connected;
                SwingUtilities.invokeLater(() -> walletState.setText("已连接：" + connected.address()));
                append("钱包已连接到 BSC 主网。");
                marketWorker.submit(this::refreshWalletBalances);
            } catch (Exception ex) { append("钱包连接失败：" + ChainTrader.safeError(ex, endpoint)); }
            finally { if (key != null) Arrays.fill(key, '\0'); }
        });
    }

    static boolean validRpc(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            return ("wss".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getRawUserInfo() == null;
        } catch (Exception ignored) { return false; }
    }

    void rememberRpc() { rememberRpc(new String(rpc.getPassword()).trim()); }
    void rememberRpc(String endpoint) {
        if (!validRpc(endpoint) || endpoint.equals(savedRpc)) return;
        worker.submit(() -> {
            try {
                WalletVault.saveRpc(endpoint);
                savedRpc = endpoint;
                append("RPC 节点已保存到 " + WalletVault.storageDisplayName() + "。");
            } catch (Exception ex) { append("RPC 保存失败：" + ex.getMessage()); }
        });
    }

    void restoreConnection() {
        worker.submit(() -> {
            try {
                boolean walletSaved = WalletVault.hasWallet();
                if (!WalletVault.hasRpc()) {
                    if (walletSaved) append("已找到本机安全库钱包。填写一次 RPC 节点后会自动保存。");
                    return;
                }
                String endpoint = WalletVault.loadRpc();
                if (!validRpc(endpoint)) { append("已保存的 RPC 地址格式无效，请重新填写。"); return; }
                savedRpc = endpoint;
                SwingUtilities.invokeLater(() -> {
                    rpc.setText(endpoint);
                    if (walletSaved) unlockWallet();
                    else append("RPC 已自动恢复；首次使用请导入钱包。");
                });
            } catch (Exception ex) { append("恢复节点或钱包失败：" + ex.getMessage()); }
        });
    }

    void lockWallet() {
        walletGeneration++;
        tradeGeneration++;
        ChainTrader old = trader;
        trader = null;
        live.setSelected(false);
        autoBuyEnabled = false;
        if (old != null) worker.submit(old::close);
        walletState.setText("钱包未连接");
        bnbLabel.setText("BNB  未连接");
        usdtLabel.setText("USDT  未连接");
        for (DetailFrame detail : detailWindows.values()) {
            detail.position.setText("钱包未连接");
            detail.positionValue.setText("—");
        }
        append("钱包已断开，真实自动买入已关闭。");
    }

    void previewSelected() {
        int selected = tokens.getSelectedRow();
        if (selected < 0) { JOptionPane.showMessageDialog(this, "请先在 BSC 项目列表选中一个项目。"); return; }
        int row = tokens.convertRowIndexToModel(selected);
        String symbol = str(tokenModel.getValueAt(row, 1)), address = str(tokenModel.getValueAt(row, 13)).toLowerCase(Locale.ROOT);
        if (trader == null) { JOptionPane.showMessageDialog(this, "请先连接钱包和 BSC 节点（HTTPS 或 WSS）。"); return; }
        double amount = ((Number) buyAmount.getValue()).doubleValue(), slip = ((Number) slippage.getValue()).doubleValue();
        worker.submit(() -> {
            try {
                Map<?, ?> token = lastTokens.get(address);
                if (token == null) throw new IllegalStateException("项目数据已过期，请刷新列表。");
                MarketExtras.TokenSecurity sec = MarketExtras.inspectSecurity(address, false);
                ChainTrader.Plan plan = trader.plan(address, tokenDecimals(token, address, trader),
                    BigDecimal.valueOf(amount), num(token.get("price")), 5, 3, slip, sec.hasTransferTax(), true);
                append("报价预览：" + symbol + " · PancakeSwap " + plan.venue()
                    + " · 预计买入单价 $" + priceText(plan.executedPriceUsd())
                    + " · 价格冲击 " + String.format(Locale.ROOT, "%.2f%%", plan.impactPercent())
                    + " · 往返损耗估算 " + String.format(Locale.ROOT, "%.2f%%", plan.roundTripLossPercent())
                    + " · " + sec.summaryText() + " · 未下单。");
            } catch (Exception ex) { append("报价预览未通过：" + symbol + "；" + ex.getMessage()); }
        });
    }

    void openSelectedDetail() { openSelectedDetail(tokens); }
    void openSelectedDetail(JTable table) {
        try {
            int selected = table.getSelectedRow();
            if (selected < 0) { append("请先选中项目，再打开详情。"); return; }
            int row = table.convertRowIndexToModel(selected);
            String address = str(tokenModel.getValueAt(row, 13)).toLowerCase(Locale.ROOT);
            Map<?, ?> token = lastTokens.get(address);
            if (token == null) { append("项目数据已过期，请刷新后重试。"); return; }
            DetailFrame detail = detailWindows.computeIfAbsent(address, DetailFrame::new);
            detail.refresh(token, str(tokenModel.getValueAt(row, 0)));
            detail.setVisible(true);
            detail.toFront();
            detail.requestFocus();
            detail.refreshPosition();
        } catch (Exception ex) { append("项目详情打开失败：" + ex.getClass().getSimpleName() + " · " + ex.getMessage()); }
    }

    final class DetailFrame extends JFrame {
        final String address;
        final JLabel name = new JLabel(), symbol = new JLabel(), rank = muted(""), change = new JLabel();
        final JLabel cap = new JLabel(), fdv = new JLabel(), volume24 = new JLabel(), liq = new JLabel(), holders = new JLabel(), range = new JLabel();
        final JLabel sampleAmpLabel = new JLabel("—"), securityDetailLabel = muted("安全详情加载中…");
        final JLabel position = new JLabel("连接钱包后显示"), positionValue = new JLabel("—"), cost = new JLabel("未录入成本");
        final JLabel tradeStatus = muted("填写数量，先预览，再确认链上交易。限价与价格区间提醒需保持监控运行。");
        final JTextField tradeAmount = new JTextField("10", 7), targetPrice = new JTextField("", 9);
        final JTextField channelLowField = new JTextField("", 8), channelHighField = new JTextField("", 8);
        final JLabel holderStatus = muted("免费前 10 来自 GoPlus；付费前 100 需要 Etherscan V2 Standard+。两种快照独立保存。");
        final DefaultTableModel holderModel = new DefaultTableModel(new String[]{"排名", "地址", "持仓数量（API）", "较上次变化"}, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        final JTable holderTable = new JTable(holderModel);
        final RollingPriceLabel rollingPrice = new RollingPriceLabel();

        DetailFrame(String address) {
            super("项目详情 · " + shortAddress(address));
            this.address = address;
            setIconImages(APP_ICONS);
            setSize(1080, 930);
            setLocationRelativeTo(AlphaMonitor.this);
            setDefaultCloseOperation(DISPOSE_ON_CLOSE);
            addWindowListener(new WindowAdapter() { @Override public void windowClosed(WindowEvent e) { detailWindows.remove(address); } });

            JPanel root = new JPanel(new BorderLayout());
            root.setBackground(CANVAS);
            root.setBorder(new EmptyBorder(22, 26, 22, 26));
            JPanel content = new JPanel();
            content.setOpaque(false);
            content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));

            JPanel hero = card(new BorderLayout(16, 8));
            hero.setMaximumSize(new Dimension(Integer.MAX_VALUE, 148));
            JPanel identity = new JPanel();
            identity.setOpaque(false);
            identity.setLayout(new BoxLayout(identity, BoxLayout.Y_AXIS));
            name.setFont(new Font("SansSerif", Font.BOLD, 27));
            name.setForeground(INK);
            symbol.setFont(new Font("SansSerif", Font.PLAIN, 15));
            symbol.setForeground(MUTED);
            identity.add(name);
            identity.add(Box.createVerticalStrut(4));
            identity.add(symbol);
            identity.add(Box.createVerticalStrut(6));
            identity.add(rank);
            identity.add(Box.createVerticalStrut(4));
            identity.add(securityDetailLabel);

            JPanel priceBox = new JPanel();
            priceBox.setOpaque(false);
            priceBox.setLayout(new BoxLayout(priceBox, BoxLayout.Y_AXIS));
            rollingPrice.setAlignmentX(Component.RIGHT_ALIGNMENT);
            change.setAlignmentX(Component.RIGHT_ALIGNMENT);
            change.setFont(new Font("SansSerif", Font.BOLD, 15));
            priceBox.add(rollingPrice);
            priceBox.add(change);
            hero.add(identity, BorderLayout.WEST);
            hero.add(priceBox, BorderLayout.EAST);
            content.add(hero);
            content.add(Box.createVerticalStrut(12));

            JPanel stats = new JPanel(new GridLayout(2, 4, 12, 12));
            stats.setOpaque(false);
            stats.add(metric("市值", cap));
            stats.add(metric("完全稀释估值", fdv));
            stats.add(metric("24h 成交额", volume24));
            stats.add(metric("流动性", liq));
            stats.add(metric("持有人总数", holders));
            stats.add(metric("24h 区间与振幅", range));
            stats.add(metric("1h 采样区间幅度", sampleAmpLabel));
            JLabel pnlLabel = new JLabel("—");
            stats.add(metric("估算持仓浮盈亏", pnlLabel));
            this.pnlView = pnlLabel;
            stats.setMaximumSize(new Dimension(Integer.MAX_VALUE, 206));
            content.add(stats);
            content.add(Box.createVerticalStrut(12));

            JPanel wallet = new JPanel(new GridLayout(1, 3, 12, 12));
            wallet.setOpaque(false);
            wallet.add(metric("我的持仓", position));
            wallet.add(metric("持仓现值", positionValue));
            wallet.add(metric("持仓成本", cost));
            wallet.setMaximumSize(new Dimension(Integer.MAX_VALUE, 98));
            content.add(wallet);
            content.add(Box.createVerticalStrut(12));

            JPanel trade = card(new BorderLayout(0, 8));
            trade.setMaximumSize(new Dimension(Integer.MAX_VALUE, 245));
            trade.add(new JLabel("现价买卖 · 本地限价 · 价格区间上下轨监控（买入填 USDT，卖出填代币数量）"), BorderLayout.NORTH);
            JPanel tradeBody = new JPanel();
            tradeBody.setOpaque(false);
            tradeBody.setLayout(new BoxLayout(tradeBody, BoxLayout.Y_AXIS));

            JPanel tradeInputs = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
            tradeInputs.setOpaque(false);
            tradeInputs.add(new JLabel("数量"));
            tradeInputs.add(tradeAmount);
            tradeInputs.add(new JLabel("限价 $"));
            tradeInputs.add(targetPrice);
            JButton buyPreview = new JButton("预览买入"), sellPreview = new JButton("预览卖出");
            JButton buy = new JButton("现价买入"), sell = new JButton("现价卖出");
            JButton limitBuy = new JButton("限价买入"), limitSell = new JButton("限价卖出"), cancelLimit = new JButton("取消限价");
            for (JButton button : List.of(buyPreview, sellPreview, buy, sell, limitBuy, limitSell, cancelLimit))
                styleButton(button, button == buy);
            for (JButton button : List.of(buyPreview, sellPreview, buy, sell, limitBuy, limitSell, cancelLimit))
                tradeInputs.add(button);
            tradeBody.add(tradeInputs);

            JPanel channelRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
            channelRow.setOpaque(false);
            channelRow.add(new JLabel("价格区间提醒：下沿 $"));
            channelRow.add(channelLowField);
            channelRow.add(new JLabel("上沿 $"));
            channelRow.add(channelHighField);
            JButton setChannelBtn = new JButton("开启区间提醒"), clearChannelBtn = new JButton("关闭区间提醒"), setCost = new JButton("录入持仓成本");
            styleButton(setChannelBtn, false);
            styleButton(clearChannelBtn, false);
            styleButton(setCost, false);
            channelRow.add(setChannelBtn);
            channelRow.add(clearChannelBtn);
            channelRow.add(setCost);
            tradeBody.add(channelRow);

            PriceChannel existingCh = priceChannels.get(address);
            if (existingCh != null) {
                if (existingCh.lower() != null) channelLowField.setText(String.valueOf(existingCh.lower()));
                if (existingCh.upper() != null) channelHighField.setText(String.valueOf(existingCh.upper()));
            }

            trade.add(tradeBody, BorderLayout.CENTER);
            trade.add(tradeStatus, BorderLayout.SOUTH);

            buyPreview.addActionListener(e -> tradeAction("买入", false));
            sellPreview.addActionListener(e -> tradeAction("卖出", false));
            buy.addActionListener(e -> tradeAction("买入", true));
            sell.addActionListener(e -> tradeAction("卖出", true));
            limitBuy.addActionListener(e -> setLimit("买入"));
            limitSell.addActionListener(e -> setLimit("卖出"));
            cancelLimit.addActionListener(e -> { limitOrders.remove(address); tradeStatus.setText("本项目本地限价监控已取消。"); });
            setCost.addActionListener(e -> editCost());
            setChannelBtn.addActionListener(e -> {
                try {
                    String lTxt = channelLowField.getText().trim(), uTxt = channelHighField.getText().trim();
                    if (lTxt.isEmpty() && uTxt.isEmpty()) throw new IllegalArgumentException("请至少填写下沿价格或上沿价格。");
                    Double lo = lTxt.isEmpty() ? null : Double.parseDouble(lTxt);
                    Double hi = uTxt.isEmpty() ? null : Double.parseDouble(uTxt);
                    if ((lo != null && lo <= 0) || (hi != null && hi <= 0)) throw new IllegalArgumentException("价格必须大于 0。");
                    if (lo != null && hi != null && lo >= hi) throw new IllegalArgumentException("下沿价格必须小于上沿价格。");
                    priceChannels.put(address, new PriceChannel(lo, hi));
                    tradeStatus.setText("已开启价格区间提醒：" + (lo == null ? "—" : "$" + priceText(lo)) + " ~ " + (hi == null ? "—" : "$" + priceText(hi)) + "（需主界面开启监控）");
                } catch (Exception ex) { tradeStatus.setText("区间设置无效：" + ex.getMessage()); }
            });
            clearChannelBtn.addActionListener(e -> {
                priceChannels.remove(address);
                tradeStatus.setText("价格区间提醒已关闭。");
            });

            content.add(trade);
            content.add(Box.createVerticalStrut(12));

            JPanel contract = card(new BorderLayout(10, 5));
            contract.setMaximumSize(new Dimension(Integer.MAX_VALUE, 96));
            JLabel full = new JLabel(address);
            full.setFont(new Font("Monospaced", Font.PLAIN, 12));
            full.setForeground(INK);
            JButton copy = new JButton("复制地址");
            styleButton(copy, false);
            copy.addActionListener(e -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(address), null));
            contract.add(muted("BSC 合约地址 · 安全与税率状态见上方摘要"), BorderLayout.NORTH);
            contract.add(full, BorderLayout.CENTER);
            contract.add(copy, BorderLayout.EAST);
            content.add(contract);
            content.add(Box.createVerticalStrut(12));

            JPanel topHolders = card(new BorderLayout(0, 8));
            topHolders.setMaximumSize(new Dimension(Integer.MAX_VALUE, 420));
            JPanel holderBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
            holderBar.setOpaque(false);
            JPasswordField apiKey = new JPasswordField(20);
            JButton loadHolders = new JButton("付费前 100");
            styleButton(loadHolders, false);
            JButton freeHolders = new JButton("免费前 10");
            styleButton(freeHolders, false);
            holderBar.add(freeHolders);
            holderBar.add(new JLabel("Etherscan V2 Key（前 100）"));
            holderBar.add(apiKey);
            holderBar.add(loadHolders);
            topHolders.add(holderBar, BorderLayout.NORTH);
            styleTable(holderTable);
            holderTable.setRowHeight(32);
            JScrollPane holderScroll = new JScrollPane(holderTable);
            holderScroll.setPreferredSize(new Dimension(0, 300));
            topHolders.add(holderScroll, BorderLayout.CENTER);
            topHolders.add(holderStatus, BorderLayout.SOUTH);
            loadHolders.addActionListener(e -> {
                char[] chars = apiKey.getPassword();
                try {
                    String typed = new String(chars).trim();
                    if (!typed.isEmpty()) rememberApiKey(typed);
                    loadHolders();
                } catch (IllegalArgumentException ex) { holderStatus.setText(ex.getMessage()); }
                finally { Arrays.fill(chars, '\0'); apiKey.setText(""); }
            });
            freeHolders.addActionListener(e -> loadFreeHolders());
            content.add(topHolders);

            JScrollPane scroll = new JScrollPane(content);
            scroll.setBorder(null);
            scroll.getViewport().setBackground(CANVAS);
            root.add(scroll);
            setContentPane(root);

            riskWorker.submit(() -> {
                MarketExtras.TokenSecurity sec = MarketExtras.inspectSecurity(address, false);
                mintStatuses.put(address, sec.badge());
                SwingUtilities.invokeLater(() -> {
                    if (isDisplayable()) securityDetailLabel.setText(sec.summaryText());
                });
            });
        }

        final JLabel pnlView;

        JPanel metric(String title, JLabel value) {
            JPanel panel = card(new BorderLayout(0, 6));
            panel.add(muted(title), BorderLayout.NORTH);
            value.setFont(new Font("SansSerif", Font.BOLD, 15));
            value.setForeground(INK);
            panel.add(value, BorderLayout.CENTER);
            return panel;
        }

        void refresh(Map<?, ?> token, String marketRank) {
            name.setText(str(token.get("name")));
            symbol.setText(str(token.get("symbol")) + "  ·  BSC");
            boolean custom = token.containsKey("source");
            String label = custom ? "自选合约 · DEX 报价" : "Alpha BSC 市值排名 " + (marketRank.equals("0") || marketRank.equals("—") ? "—" : "#" + marketRank);
            String badge = mintStatuses.getOrDefault(address, "? 待核验");
            PositionAnomalyMonitor.ChipSummary chip = anomalyMonitor.summaryFor(address);
            Double alphaPct = anomalyMonitor.cachedAlphaCustodyPercent(address);
            String alphaTag = alphaPct != null && alphaPct > 0 ? String.format(Locale.ROOT, "   ·   币安Alpha仓 %.2f%%", alphaPct) : "";
            String chipTag = chip != null ? String.format(Locale.ROOT, "   ·   外部前10 %.2f%%", chip.top10RealPercent()) : "";
            rank.setText(label + "   ·   风险/增发 " + badge + alphaTag + chipTag);
            rank.setForeground(badge.startsWith("!") || (chip != null && chip.top10RealPercent() >= 60.0) ? RED_DANGER : MUTED);
            MarketExtras.TokenSecurity sec = MarketExtras.cachedSecurity(address);
            if (sec != null) securityDetailLabel.setText(sec.summaryText());

            double price = num(token.get("price")), day = num(token.get("percentChange24h"));
            rollingPrice.setPrice(price);
            change.setText(percentText(day) + "  24h");
            change.setForeground(day < 0 ? new Color(189, 61, 69) : GREEN);
            cap.setText(compact(num(token.get("marketCap"))));
            fdv.setText(compact(num(token.get("fdv"))));
            volume24.setText(compact(num(token.get("volume24h"))));
            liq.setText(compact(num(token.get("liquidity"))));
            double holderCnt = num(token.get("holders"));
            holders.setText(holderCnt > 0 ? String.format(Locale.ROOT, "%,.0f", holderCnt) : "—");

            double lo24 = num(token.get("priceLow24h")), hi24 = num(token.get("priceHigh24h"));
            if (lo24 > 0 && hi24 >= lo24) {
                double effLo = price > 0 ? Math.min(lo24, price) : lo24;
                double effHi = price > 0 ? Math.max(hi24, price) : hi24;
                double amp24 = 100.0 * (effHi - effLo) / effLo;
                range.setText(priceText(effLo) + " — " + priceText(effHi) + String.format(Locale.ROOT, " (%.1f%%)", amp24));
            } else {
                range.setText("—");
            }

            double sampAmp = sampledAmplitude(address, System.currentTimeMillis(), 3600_000L);
            sampleAmpLabel.setText(Double.isFinite(sampAmp) ? String.format(Locale.ROOT, "%.2f%%", sampAmp) : "采样积累中");
        }

        void refreshPosition() {
            ChainTrader connected = trader;
            if (connected == null) { position.setText("钱包未连接"); positionValue.setText("—"); pnlView.setText("—"); return; }
            marketWorker.submit(() -> {
                try {
                    Map<?, ?> token = lastTokens.get(address);
                    if (token == null) return;
                    int decimals = tokenDecimals(token, address, connected);
                    BigDecimal held = new BigDecimal(connected.balance(address)).movePointLeft(decimals);
                    double price = num(token.get("price"));
                    double value = held.doubleValue() * price;
                    SwingUtilities.invokeLater(() -> {
                        if (trader != connected || !isDisplayable()) return;
                        position.setText(held.stripTrailingZeros().toPlainString() + " " + str(token.get("symbol")));
                        positionValue.setText("$" + String.format(Locale.ROOT, "%,.2f", value));
                        refreshCost(held, price, connected.address());
                    });
                } catch (Exception ex) { SwingUtilities.invokeLater(() -> position.setText("余额读取失败")); }
            });
        }

        void refreshCost(BigDecimal held, double currentPrice, String wallet) {
            try {
                Path file = costFile(wallet, address);
                if (!Files.exists(file)) { cost.setText("未录入成本"); pnlView.setText("—"); return; }
                BigDecimal unit = new BigDecimal(Files.readString(file, StandardCharsets.UTF_8).trim());
                BigDecimal totalCost = unit.multiply(held);
                cost.setText("$" + priceText(unit.doubleValue()) + " / 枚 · 合计 $" + totalCost.setScale(2, RoundingMode.HALF_UP));
                if (unit.signum() > 0 && held.signum() > 0 && currentPrice > 0) {
                    double curVal = held.doubleValue() * currentPrice;
                    double pnlUsd = curVal - totalCost.doubleValue();
                    double pnlPct = 100.0 * (currentPrice / unit.doubleValue() - 1.0);
                    pnlView.setText(String.format(Locale.ROOT, "%+$%,.2f (%+.2f%%)", pnlUsd, pnlPct));
                    pnlView.setForeground(pnlUsd >= 0 ? GREEN : RED_DANGER);
                } else {
                    pnlView.setText("—");
                    pnlView.setForeground(INK);
                }
            } catch (Exception ex) { cost.setText("成本记录读取失败"); pnlView.setText("—"); }
        }

        void editCost() {
            ChainTrader connected = trader;
            if (connected == null) { tradeStatus.setText("先连接钱包，再录入该钱包的持仓成本。"); return; }
            String input = JOptionPane.showInputDialog(this, "平均买入单价（USDT/枚，手动记录）：", "录入持仓成本", JOptionPane.QUESTION_MESSAGE);
            if (input == null) return;
            try {
                BigDecimal unit = new BigDecimal(input.trim());
                if (unit.signum() < 0) throw new IllegalArgumentException("成本不能为负数");
                Path file = costFile(connected.address(), address);
                Files.createDirectories(file.getParent());
                Files.writeString(file, unit.toPlainString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                refreshPosition();
            } catch (Exception ex) { JOptionPane.showMessageDialog(this, "保存成本失败：" + ex.getMessage()); }
        }

        BigDecimal enteredAmount() {
            BigDecimal amount = new BigDecimal(tradeAmount.getText().trim());
            if (amount.signum() <= 0) throw new IllegalArgumentException("数量必须大于 0。");
            return amount;
        }

        void tradeAction(String side, boolean execute) {
            ChainTrader connected = trader;
            if (connected == null) { tradeStatus.setText("请先在“交易与钱包”连接钱包。"); return; }
            BigDecimal amount;
            try { amount = enteredAmount(); } catch (Exception ex) { tradeStatus.setText("数量无效：" + ex.getMessage()); return; }
            if (execute && "买入".equals(side) && !canSpendDaily(amount.doubleValue())) { tradeStatus.setText("买入超过今日剩余额度。"); return; }
            double slip = ((Number) slippage.getValue()).doubleValue();
            double maxTax = ((Number) maxTaxSpinner.getValue()).doubleValue();
            boolean blockMint = blockMintableBox.isSelected();
            tradeStatus.setText("正在核验合约安全并获取 PancakeSwap " + side + "报价…");

            marketWorker.submit(() -> {
                boolean reserved = false;
                try {
                    Map<?, ?> token = lastTokens.get(address);
                    if (token == null) throw new IllegalStateException("项目数据已过期，请刷新。");
                    String sym = str(token.get("symbol"));
                    int decimals = tokenDecimals(token, address, connected);
                    MarketExtras.TokenSecurity sec = MarketExtras.inspectSecurity(address, false);
                    String riskWarn = "买入".equals(side) ? sec.tradeBlockReason(maxTax, blockMint) : "";

                    ChainTrader.Plan plan = "买入".equals(side)
                        ? connected.plan(address, decimals, amount, num(token.get("price")), 5, 3, slip, sec.hasTransferTax(), true)
                        : connected.sellPlan(address, decimals, amount, num(token.get("price")), 5, 3, slip, sec.hasTransferTax());

                    String summary = side + " " + amount + ("买入".equals(side) ? " USDT" : " " + sym)
                        + " · PancakeSwap " + plan.venue()
                        + " · 预计单价 $" + priceText(plan.executedPriceUsd())
                        + " · 冲击 " + String.format(Locale.ROOT, "%.2f%%", plan.impactPercent())
                        + ("买入".equals(side) ? String.format(Locale.ROOT, " · 往返损耗 %.2f%%", plan.roundTripLossPercent()) : "");

                    if (!execute) {
                        SwingUtilities.invokeLater(() -> tradeStatus.setText("报价预览：" + summary + (riskWarn.isEmpty() ? "" : " · ⚠ " + riskWarn) + " · 未下单"));
                        return;
                    }

                    String dialogMsg = summary + "\n" + sec.summaryText()
                        + (riskWarn.isEmpty() ? "" : "\n⚠ 风控提示：" + riskWarn)
                        + "\n\n将使用本机钱包发送真实链上交易，是否继续？";
                    final int[] approved = new int[1];
                    SwingUtilities.invokeAndWait(() -> approved[0] = JOptionPane.showConfirmDialog(this, dialogMsg, "确认现价" + side, JOptionPane.YES_NO_OPTION));
                    if (approved[0] != JOptionPane.YES_OPTION || trader != connected) {
                        SwingUtilities.invokeLater(() -> tradeStatus.setText("已取消交易。"));
                        return;
                    }

                    SwingUtilities.invokeLater(() -> tradeStatus.setText("正在模拟、发送并等待" + side + "回执确认…"));
                    if ("买入".equals(side)) {
                        if (!reserveDaily(amount.doubleValue())) throw new IllegalStateException("今日买入额度不足。");
                        reserved = true;
                    }
                    ChainTrader.ExecutionResult exec = "买入".equals(side) ? connected.buyWithReceipt(plan) : connected.sellWithReceipt(plan);
                    if ("REVERTED".equals(exec.status())) {
                        if (reserved) { releaseDaily(amount.doubleValue()); reserved = false; }
                        recordTradeSafe(address, sym, 0, "REVERTED:" + exec.swapHash());
                        throw new IllegalStateException("链上执行回滚（status=0x0），未成交，额度已自动退回。哈希：" + shortAddress(exec.swapHash()));
                    }
                    if ("买入".equals(side)) {
                        if ("CONFIRMED".equals(exec.status())) {
                            BigDecimal got = new BigDecimal(exec.receivedRaw()).movePointLeft(decimals);
                            recordTradeSafe(address, sym, amount.doubleValue(), "CONFIRMED:" + exec.swapHash() + ":got=" + got.stripTrailingZeros().toPlainString());
                        } else {
                            pendingSwaps.put(exec.swapHash(), new PendingSwap(address, sym, decimals, amount.doubleValue(), exec.swapHash(), exec.approveHash(), true, System.currentTimeMillis()));
                            recordTradeSafe(address, sym, amount.doubleValue(), "PENDING:" + exec.swapHash());
                        }
                        updateQuotaLabel();
                    }
                    append("详情页" + side + " [" + exec.status() + "]：" + sym + "；主哈希 " + exec.swapHash()
                        + (exec.approveHash().isEmpty() ? "" : "；授权哈希 " + shortAddress(exec.approveHash())));
                    SwingUtilities.invokeLater(() -> tradeStatus.setText(side + exec.message() + " · 哈希 " + shortAddress(exec.swapHash())));
                    marketWorker.submit(this::refreshPosition);
                    marketWorker.submit(AlphaMonitor.this::refreshWalletBalances);
                } catch (Exception ex) {
                    if (reserved) { releaseDaily(amount.doubleValue()); updateQuotaLabel(); }
                    SwingUtilities.invokeLater(() -> tradeStatus.setText(side + "未完成：" + ChainTrader.safeError(ex, new String(rpc.getPassword()).trim())));
                }
            });
        }

        void setLimit(String side) {
            ChainTrader connected = trader;
            if (connected == null) { tradeStatus.setText("先连接钱包。限价触发时需保持连接和客户端运行。"); return; }
            if (active == null) { tradeStatus.setText("请先在主界面点击“开始监控”；本地限价依赖市场刷新。"); return; }
            try {
                BigDecimal amount = enteredAmount();
                double target = Double.parseDouble(targetPrice.getText().trim());
                if (!Double.isFinite(target) || target <= 0) throw new IllegalArgumentException("限价必须大于 0。");
                if ("买入".equals(side) && !canSpendDaily(amount.doubleValue())) throw new IllegalArgumentException("超过今日剩余买入额度。");
                String condition = "买入".equals(side) ? "≤" : "≥";
                int ok = JOptionPane.showConfirmDialog(this,
                    "当监控价格 " + condition + " $" + priceText(target) + " 时，自动查询链上报价并尝试真实" + side + "。\n客户端必须保持运行；只在本次运行有效。确认？",
                    "设置本地限价触发", JOptionPane.YES_NO_OPTION);
                if (ok != JOptionPane.YES_OPTION) return;
                limitOrders.put(address, new LimitOrder(side, amount, target, connected.address()));
                tradeStatus.setText("本地限价已设置：" + side + " " + amount + "，触发价 $" + priceText(target) + "。关闭客户端或紧急停止即失效。");
            } catch (Exception ex) { tradeStatus.setText("限价参数无效：" + ex.getMessage()); }
        }

        void loadHolders() {
            String key = holderApiKey;
            if (key.isBlank()) { holderStatus.setText("请填 Etherscan API V2 Standard 或更高方案的 Key；普通 BSC RPC 不能用于此接口。"); return; }
            holderStatus.setText("正在查询 BSC 前 100 持仓…");
            marketWorker.submit(() -> {
                try {
                    String url = "https://api.etherscan.io/v2/api?chainid=56&module=token&action=topholders&contractaddress=" + address + "&offset=100&apikey=" + URLEncoder.encode(key, StandardCharsets.UTF_8);
                    HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(25)).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                    Map<?, ?> body = map(new Json(response.body()).parse());
                    if (!(body.get("result") instanceof List<?> results))
                        throw new IOException("API 未返回 BSC 持仓列表：" + str(body.get("message")) + " " + str(body.get("result")));
                    if (results.isEmpty()) throw new IOException("API 未返回地址。");
                    LinkedHashMap<String, BigDecimal> current = new LinkedHashMap<>();
                    for (Object item : results) {
                        Map<?, ?> row = map(item);
                        String owner = str(row.get("TokenHolderAddress"));
                        if (!owner.matches("0x[0-9a-fA-F]{40}")) continue;
                        current.put(owner.toLowerCase(Locale.ROOT), new BigDecimal(str(row.get("TokenHolderQuantity"))));
                        if (current.size() == 100) break;
                    }
                    if (current.isEmpty()) throw new IOException("API 列表格式不符合预期。");
                    Path snapshot = detailData.resolve("holders-" + address + ".tsv");
                    Map<String, BigDecimal> previous = new HashMap<>();
                    String previousTime = "";
                    if (Files.exists(snapshot)) {
                        for (String line : Files.readAllLines(snapshot, StandardCharsets.UTF_8)) {
                            String[] fields = line.split("\\t");
                            if (fields.length == 2 && fields[0].startsWith("0x")) {
                                try { previous.put(fields[0], new BigDecimal(fields[1])); } catch (NumberFormatException ignored) {}
                            } else if (fields.length == 2 && fields[0].equals("time")) previousTime = fields[1];
                        }
                    }
                    List<Object[]> display = new ArrayList<>();
                    int index = 1;
                    for (var entry : current.entrySet()) {
                        BigDecimal before = previous.get(entry.getKey());
                        String addrLabel = PositionAnomalyMonitor.formatHolderAddress(entry.getKey(), "", addressLabels);
                        display.add(new Object[]{index++, addrLabel, entry.getValue().stripTrailingZeros().toPlainString(),
                            before == null ? "首次记录" : entry.getValue().subtract(before).toPlainString()});
                    }
                    int exited = 0;
                    for (var entry : previous.entrySet()) {
                        if (!current.containsKey(entry.getKey())) {
                            String addrLabel = PositionAnomalyMonitor.formatHolderAddress(entry.getKey(), "", addressLabels);
                            display.add(new Object[]{"退出", addrLabel, "不在当前前 100", "上次 " + entry.getValue().stripTrailingZeros().toPlainString()});
                            exited++;
                        }
                    }
                    String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    StringBuilder data = new StringBuilder("time\t" + stamp + "\n");
                    current.forEach((owner, amount) -> data.append(owner).append('\t').append(amount).append('\n'));
                    Files.createDirectories(snapshot.getParent());
                    Files.writeString(snapshot, data, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    String baseline = previousTime;
                    int exitedCount = exited;
                    int currentCount = current.size();
                    SwingUtilities.invokeLater(() -> {
                        if (!isDisplayable()) return;
                        holderModel.setRowCount(0);
                        for (Object[] row : display) holderModel.addRow(row);
                        holderStatus.setText("Etherscan 付费前 100 · 当前 " + currentCount + " 个地址 · " + stamp
                            + (baseline.isEmpty() ? " · 首次快照" : " · 较 " + baseline + " 变化，退出榜单 " + exitedCount + " 个"));
                    });
                } catch (Exception ex) {
                    String safe = str(ex.getMessage()).replace(key, "[API Key]");
                    SwingUtilities.invokeLater(() -> holderStatus.setText("前 100 查询失败：" + safe));
                }
            });
        }

        void loadFreeHolders() {
            holderStatus.setText("正在查询 GoPlus 免费前 10 持有人…");
            marketWorker.submit(() -> {
                try {
                    String url = "https://api.gopluslabs.io/api/v1/token_security/56?contract_addresses=" + address;
                    HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(25)).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (response.statusCode() != 200) throw new IOException("GoPlus HTTP " + response.statusCode());
                    Map<?, ?> body = map(new Json(response.body()).parse());
                    if (!"1".equals(str(body.get("code")))) throw new IOException("GoPlus：" + str(body.get("message")));
                    Object item = map(body.get("result")).get(address.toLowerCase(Locale.ROOT));
                    if (!(map(item).get("holders") instanceof List<?> rows) || rows.isEmpty())
                        throw new IOException("GoPlus 未返回此合约的前 10 持有人；可能是接口限流或暂未收录。");
                    LinkedHashMap<String, BigDecimal> current = new LinkedHashMap<>();
                    Map<String, String> apiTags = new HashMap<>();
                    Map<String, Double> pctMap = new HashMap<>();
                    for (Object element : rows) {
                        Map<?, ?> row = map(element);
                        String owner = str(row.get("address")).toLowerCase(Locale.ROOT);
                        if (!owner.matches("0x[0-9a-f]{40}")) continue;
                        current.put(owner, new BigDecimal(str(row.get("balance"))));
                        apiTags.put(owner, str(row.get("tag")));
                        pctMap.put(owner, num(row.get("percent")) * 100.0);
                        if (current.size() == 10) break;
                    }
                    if (current.isEmpty()) throw new IOException("GoPlus 持仓数据格式无效。");
                    Path snapshot = detailData.resolve("holders-goplus-top10-" + address + ".tsv");
                    Map<String, BigDecimal> previous = new HashMap<>();
                    String previousTime = "";
                    if (Files.exists(snapshot)) {
                        for (String line : Files.readAllLines(snapshot, StandardCharsets.UTF_8)) {
                            String[] fields = line.split("\\t");
                            if (fields.length != 2) continue;
                            if (fields[0].equals("time")) previousTime = fields[1];
                            else if (fields[0].startsWith("0x")) {
                                try { previous.put(fields[0], new BigDecimal(fields[1])); } catch (NumberFormatException ignored) {}
                            }
                        }
                    }
                    List<Object[]> display = new ArrayList<>();
                    int index = 1;
                    for (var entry : current.entrySet()) {
                        BigDecimal before = previous.get(entry.getKey());
                        String addrLabel = PositionAnomalyMonitor.formatHolderAddress(entry.getKey(), apiTags.get(entry.getKey()), addressLabels);
                        double p = pctMap.getOrDefault(entry.getKey(), 0.0);
                        String qtyStr = entry.getValue().stripTrailingZeros().toPlainString()
                            + (p > 0 ? String.format(Locale.ROOT, " (%.2f%%)", p) : "");
                        display.add(new Object[]{index++, addrLabel, qtyStr,
                            before == null ? "首次记录" : entry.getValue().subtract(before).stripTrailingZeros().toPlainString()});
                    }
                    int exited = 0;
                    for (var entry : previous.entrySet()) {
                        if (!current.containsKey(entry.getKey())) {
                            String addrLabel = PositionAnomalyMonitor.formatHolderAddress(entry.getKey(), "", addressLabels);
                            display.add(new Object[]{"退出", addrLabel, "不在当前前 10", "上次 " + entry.getValue().stripTrailingZeros().toPlainString()});
                            exited++;
                        }
                    }
                    String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    StringBuilder data = new StringBuilder("time\t" + stamp + "\n");
                    current.forEach((owner, amount) -> data.append(owner).append('\t').append(amount).append('\n'));
                    Files.createDirectories(snapshot.getParent());
                    Files.writeString(snapshot, data, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    String baseline = previousTime;
                    int exitedCount = exited;
                    int currentCount = current.size();
                    SwingUtilities.invokeLater(() -> {
                        if (!isDisplayable()) return;
                        holderModel.setRowCount(0);
                        for (Object[] row : display) holderModel.addRow(row);
                        holderStatus.setText("GoPlus 免费前 10 · " + currentCount + " 个地址 · " + stamp
                            + (baseline.isEmpty() ? " · 首次快照" : " · 较 " + baseline + " 变化，退出榜单 " + exitedCount + " 个"));
                    });
                } catch (Exception ex) { SwingUtilities.invokeLater(() -> holderStatus.setText("GoPlus 前 10 查询失败：" + str(ex.getMessage()))); }
            });
        }
    }

    static final class RollingPriceLabel extends JComponent {
        double lastPrice = Double.NaN;
        String previous = "—", current = "—";
        long changedAt;
        int direction;
        final javax.swing.Timer timer = new javax.swing.Timer(25, e -> {
            repaint();
            if (System.nanoTime() - changedAt > 450_000_000L) ((javax.swing.Timer) e.getSource()).stop();
        });

        RollingPriceLabel() { setPreferredSize(new Dimension(335, 62)); setMaximumSize(new Dimension(335, 62)); setOpaque(false); }
        @Override public javax.accessibility.AccessibleContext getAccessibleContext() {
            if (accessibleContext == null) accessibleContext = new AccessibleJComponent() {};
            return accessibleContext;
        }
        void setPrice(double price) {
            String next = "$" + priceText(price);
            getAccessibleContext().setAccessibleName("当前价格 " + next);
            if (!next.equals(current)) {
                previous = current;
                current = next;
                direction = Double.isNaN(lastPrice) || price >= lastPrice ? 1 : -1;
                changedAt = System.nanoTime();
                timer.restart();
                repaint();
            }
            lastPrice = price;
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D draw = (Graphics2D) g.create();
            try {
                draw.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                draw.setColor(INK);
                draw.setFont(new Font("SansSerif", Font.BOLD, 34));
                FontMetrics fm = draw.getFontMetrics();
                int baseline = (getHeight() + fm.getAscent() - fm.getDescent()) / 2;
                double progress = Math.min(1, (System.nanoTime() - changedAt) / 450_000_000.0);
                if (previous.equals("—") || progress >= 1)
                    draw.drawString(current, Math.max(0, getWidth() - fm.stringWidth(current) - 3), baseline);
                else {
                    draw.setClip(0, 0, getWidth(), getHeight());
                    int shift = (int) (progress * getHeight());
                    draw.drawString(previous, Math.max(0, getWidth() - fm.stringWidth(previous) - 3), baseline - direction * shift);
                    draw.drawString(current, Math.max(0, getWidth() - fm.stringWidth(current) - 3), baseline + direction * (getHeight() - shift));
                }
            } finally { draw.dispose(); }
        }
    }

    void addField(JPanel p, String label, JComponent field) { p.add(new JLabel(label)); p.add(field); }

    void refreshFooter() {
        try {
            String url = "https://data-api.binance.vision/api/v3/ticker/price?symbols=%5B%22BTCUSDT%22%2C%22ETHUSDT%22%2C%22SOLUSDT%22%5D";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
            Object parsed = new Json(response.body()).parse();
            if (!(parsed instanceof List<?> quotes)) throw new IOException("行情格式错误");
            Map<String, Double> prices = new HashMap<>();
            for (Object item : quotes) {
                Map<?, ?> quote = map(item);
                prices.put(str(quote.get("symbol")), num(quote.get("price")));
            }
            SwingUtilities.invokeLater(() -> {
                btcLabel.setText(marketPrice("BTC", prices.get("BTCUSDT")));
                ethLabel.setText(marketPrice("ETH", prices.get("ETHUSDT")));
                solLabel.setText(marketPrice("SOL", prices.get("SOLUSDT")));
            });
        } catch (Exception ex) {
            SwingUtilities.invokeLater(() -> { btcLabel.setText("BTC  —"); ethLabel.setText("ETH  —"); solLabel.setText("SOL  —"); });
        }
        refreshWalletBalances();
        pollPendingSwaps();
    }

    void pollPendingSwaps() {
        ChainTrader connected = trader;
        if (connected == null || pendingSwaps.isEmpty()) return;
        for (PendingSwap p : new ArrayList<>(pendingSwaps.values())) {
            try {
                ChainTrader.ExecutionResult res = connected.checkPendingSwap(p.swapHash(), p.address(), p.approveHash());
                if ("CONFIRMED".equals(res.status())) {
                    if (pendingSwaps.remove(p.swapHash()) != null) {
                        BigDecimal got = new BigDecimal(res.receivedRaw()).movePointLeft(p.decimals());
                        recordTradeSafe(p.address(), p.symbol(), 0, "SETTLED_CONFIRMED:" + p.swapHash() + ":got=" + got.stripTrailingZeros().toPlainString());
                        append("回执确认：" + p.symbol() + " 链上成交已确认，实收 " + got.stripTrailingZeros().toPlainString() + " 枚；哈希 " + shortAddress(p.swapHash()));
                        updateQuotaLabel();
                    }
                } else if ("REVERTED".equals(res.status())) {
                    if (pendingSwaps.remove(p.swapHash()) != null) {
                        if (p.refundOnRevert()) {
                            releaseDaily(p.usdtSpent());
                            traded.remove(p.address());
                            recordTradeSafe(p.address(), p.symbol(), -p.usdtSpent(), "REFUNDED_REVERT:" + p.swapHash());
                        }
                        append("回执失败退回：" + p.symbol() + " 链上执行 Revert，已自动退回 $" + p.usdtSpent() + " 今日额度；哈希 " + shortAddress(p.swapHash()));
                        updateQuotaLabel();
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    static String marketPrice(String symbol, Double price) {
        return price == null || !Double.isFinite(price) || price <= 0 ? symbol + "  —" : symbol + "  $" + String.format(Locale.ROOT, "%,.2f", price);
    }

    void refreshWalletBalances() {
        ChainTrader connected = trader;
        if (connected == null) return;
        try {
            BigDecimal bnb = new BigDecimal(connected.web3.ethGetBalance(connected.address(), org.web3j.protocol.core.DefaultBlockParameterName.LATEST).send().getBalance()).movePointLeft(18);
            BigDecimal usdt = new BigDecimal(connected.balance(ChainTrader.USDT)).movePointLeft(18);
            if (trader != connected) return;
            SwingUtilities.invokeLater(() -> {
                if (trader != connected) return;
                bnbLabel.setText("BNB  " + bnb.setScale(4, RoundingMode.DOWN).toPlainString());
                usdtLabel.setText("USDT  " + usdt.setScale(2, RoundingMode.DOWN).toPlainString());
            });
        } catch (Exception ex) {
            if (trader == connected) SwingUtilities.invokeLater(() -> { bnbLabel.setText("BNB  读取失败"); usdtLabel.setText("USDT  读取失败"); });
        }
    }

    void append(String message) {
        SwingUtilities.invokeLater(() -> {
            log.append(LocalTime.now().format(CLOCK) + "  " + message + "\n");
            log.setCaretPosition(log.getDocument().getLength());
        });
    }

    void notifySystem(String title, String body) {
        Toolkit.getDefaultToolkit().beep();
        if (!sysNotify.isSelected()) return;
        String safeTitle = title.replaceAll("[\"\\\\\\n\\r]", " ");
        String safeBody = body.replaceAll("[\"\\\\\\n\\r]", " ");
        CompletableFuture.runAsync(() -> {
            try {
                if (WalletVault.isMac()) {
                    String script = "display notification \"" + safeBody + "\" with title \"" + safeTitle + "\" sound name \"Glass\"";
                    Process p = new ProcessBuilder("/usr/bin/osascript", "-e", script).start();
                    p.waitFor(4, TimeUnit.SECONDS);
                    return;
                }
                if (SystemTray.isSupported()) {
                    TrayIcon ti = trayIcon;
                    if (ti == null) {
                        synchronized (this) {
                            ti = trayIcon;
                            if (ti == null) {
                                Image iconImg = APP_ICONS.isEmpty() ? new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB) : APP_ICONS.get(0);
                                ti = new TrayIcon(iconImg, "Alpha Desk");
                                ti.setImageAutoSize(true);
                                SystemTray.getSystemTray().add(ti);
                                trayIcon = ti;
                            }
                        }
                    }
                    ti.displayMessage(safeTitle, safeBody, TrayIcon.MessageType.INFO);
                }
            } catch (Exception ignored) {}
        });
    }

    Settings settings() {
        JTextField[] fields = {oneMin, tenMin, thirtyMin, oneHour};
        double[] drops = new double[4];
        for (int i = 0; i < 4; i++) {
            String text = fields[i].getText().trim();
            drops[i] = text.isEmpty() ? 0 : Double.parseDouble(text);
            if (!Double.isFinite(drops[i]) || drops[i] < 0 || drops[i] >= 100 || (!text.isEmpty() && drops[i] == 0))
                throw new IllegalArgumentException(WINDOW_NAMES[i] + " 跌幅应在 0～100% 之间，或留空关闭。");
        }
        String instantText = instantDrop.getText().trim();
        double instant = instantText.isEmpty() ? 0 : Double.parseDouble(instantText);
        if (!Double.isFinite(instant) || instant < 0 || instant >= 100 || (!instantText.isEmpty() && instant == 0))
            throw new IllegalArgumentException("瞬时跌幅应在 0～100% 之间，或留空关闭。");

        String maxText = maxDropLimit.getText().trim();
        double maxDrop = maxText.isEmpty() ? 0 : Double.parseDouble(maxText);
        if (!Double.isFinite(maxDrop) || maxDrop < 0 || maxDrop >= 100 || (!maxText.isEmpty() && maxDrop == 0))
            throw new IllegalArgumentException("最大跌幅上限应在 0～100% 之间，或留空关闭。");
        if (maxDrop > 0) {
            if (instant > 0 && maxDrop < instant) throw new IllegalArgumentException("最大跌幅上限不能小于瞬时跌幅门槛。");
            for (int i = 0; i < 4; i++) {
                if (drops[i] > 0 && maxDrop < drops[i])
                    throw new IllegalArgumentException("最大跌幅上限不能小于 " + WINDOW_NAMES[i] + " 跌幅门槛。");
            }
        }

        String ampText = ampAlertThreshold.getText().trim();
        double ampAlert = ampText.isEmpty() ? 0 : Double.parseDouble(ampText);
        if (!Double.isFinite(ampAlert) || ampAlert < 0 || ampAlert > 10000 || (!ampText.isEmpty() && ampAlert == 0))
            throw new IllegalArgumentException("振幅告警应在 >0% 范围内，或留空关闭。");

        String pumpText = pumpAlertThreshold.getText().trim();
        double pumpAlert = pumpText.isEmpty() ? 0 : Double.parseDouble(pumpText);
        if (!Double.isFinite(pumpAlert) || pumpAlert < 0 || pumpAlert > 10000 || (!pumpText.isEmpty() && pumpAlert == 0))
            throw new IllegalArgumentException("放量拉升告警应在 >0% 范围内，或留空关闭。");

        return new Settings((int) interval.getValue(), drops, instant, maxDrop, ampAlert, pumpAlert,
            ((Number) liquidity.getValue()).doubleValue(), ((Number) volume.getValue()).doubleValue());
    }

    void loadCustomContracts() {
        try {
            if (!Files.exists(customFile)) return;
            for (String line : Files.readAllLines(customFile, StandardCharsets.UTF_8)) {
                String address = line.trim().toLowerCase(Locale.ROOT);
                if (address.matches("0x[0-9a-f]{40}")) customContracts.add(address);
            }
            append("已恢复自选 BSC 合约 " + customContracts.size() + " 个。");
        } catch (IOException ex) { append("读取自选合约失败：" + ex.getMessage()); }
    }

    void loadAddressSets() {
        loadAddressSet(favoritesFile, favorites, "收藏");
        loadAddressSet(trackedFile, trackedAddresses, "追踪地址");
        refreshFavoriteFilter();
        refreshTrackedAddressView();
    }

    void loadAddressSet(Path file, Set<String> target, String label) {
        try {
            if (!Files.exists(file)) return;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String address = line.trim().toLowerCase(Locale.ROOT);
                if (address.matches("0x[0-9a-f]{40}")) target.add(address);
            }
            append("已恢复" + label + " " + target.size() + " 个。");
        } catch (IOException ex) { append("读取" + label + "失败：" + ex.getMessage()); }
    }

    void saveAddressSet(Path file, Set<String> values) throws IOException {
        Files.createDirectories(file.getParent());
        List<String> lines = new ArrayList<>(values);
        Collections.sort(lines);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, lines, StandardCharsets.UTF_8);
        try { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException ex) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
    }

    void refreshFavoriteFilter() {
        if (favoriteSorter == null) return;
        favoriteSorter.setRowFilter(new RowFilter<>() {
            @Override public boolean include(Entry<? extends DefaultTableModel, ? extends Integer> entry) {
                return favorites.contains(entry.getStringValue(13).toLowerCase(Locale.ROOT));
            }
        });
        tokens.repaint();
        favoriteTokens.repaint();
    }

    void toggleFavorite(JTable table) {
        int selected = table.getSelectedRow();
        if (selected < 0) { JOptionPane.showMessageDialog(this, "请先选中一个项目。"); return; }
        String address = str(tokenModel.getValueAt(table.convertRowIndexToModel(selected), 13)).toLowerCase(Locale.ROOT);
        boolean added = favorites.add(address);
        if (!added) favorites.remove(address);
        try {
            saveAddressSet(favoritesFile, favorites);
            refreshFavoriteFilter();
            append((added ? "已收藏 " : "已取消收藏 ") + shortAddress(address));
        } catch (IOException ex) {
            if (added) favorites.remove(address); else favorites.add(address);
            refreshFavoriteFilter();
            JOptionPane.showMessageDialog(this, "保存收藏失败：" + ex.getMessage());
        }
    }

    void saveCustomContracts() throws IOException {
        Files.createDirectories(customFile.getParent());
        List<String> lines = new ArrayList<>(customContracts);
        Collections.sort(lines);
        Path temporary = customFile.resolveSibling(customFile.getFileName() + ".tmp");
        Files.write(temporary, lines, StandardCharsets.UTF_8);
        try { Files.move(temporary, customFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException ex) { Files.move(temporary, customFile, StandardCopyOption.REPLACE_EXISTING); }
    }

    void addCustomContract() {
        String input = JOptionPane.showInputDialog(this, "输入 BSC 代币合约地址（0x 开头，40 位十六进制）：", "添加自选合约", JOptionPane.PLAIN_MESSAGE);
        if (input == null) return;
        String address = input.trim().toLowerCase(Locale.ROOT);
        if (!address.matches("0x[0-9a-f]{40}")) { JOptionPane.showMessageDialog(this, "BSC 合约地址格式无效。"); return; }
        if (customContracts.size() >= MAX_CUSTOM_CONTRACTS && !customContracts.contains(address)) {
            JOptionPane.showMessageDialog(this, "自选合约最多 " + MAX_CUSTOM_CONTRACTS + " 个。");
            return;
        }
        customContracts.add(address);
        try { saveCustomContracts(); append("已添加自选合约 " + shortAddress(address) + "，刷新后显示行情。"); worker.submit(this::poll); }
        catch (IOException ex) { customContracts.remove(address); append("保存自选合约失败：" + ex.getMessage()); }
    }

    void importCustomContracts() {
        JTextArea input = new JTextArea(11, 52);
        input.setLineWrap(true);
        input.setWrapStyleWord(true);
        JScrollPane scroll = new JScrollPane(input);
        JButton chooseFile = new JButton("读取 TXT/CSV 文件");
        styleButton(chooseFile, false);
        chooseFile.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            try {
                Path path = chooser.getSelectedFile().toPath();
                if (Files.size(path) > 1_000_000) throw new IOException("文件不能超过 1 MB。");
                input.setText(Files.readString(path, StandardCharsets.UTF_8));
                input.setCaretPosition(0);
            } catch (IOException ex) { JOptionPane.showMessageDialog(this, "读取文件失败：" + ex.getMessage()); }
        });
        JPanel panel = new JPanel(new BorderLayout(0, 8));
        panel.add(new JLabel("粘贴 BSC 合约地址，每行一个；也可用逗号、空格或分号分隔。最多保留 " + MAX_CUSTOM_CONTRACTS + " 个自选合约。"), BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(chooseFile, BorderLayout.SOUTH);
        if (JOptionPane.showConfirmDialog(this, panel, "批量导入自选合约", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;

        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        int invalid = 0, duplicates = 0;
        for (String part : input.getText().replace("\uFEFF", "").split("[\\s,，;；]+")) {
            if (part.isBlank()) continue;
            String address = part.trim().toLowerCase(Locale.ROOT);
            if (!address.matches("0x[0-9a-f]{40}")) invalid++;
            else if (customContracts.contains(address) || !candidates.add(address)) duplicates++;
        }
        List<String> additions = new ArrayList<>();
        int remaining = Math.max(0, MAX_CUSTOM_CONTRACTS - customContracts.size());
        for (String address : candidates) {
            if (additions.size() >= remaining) break;
            additions.add(address);
        }
        int overLimit = candidates.size() - additions.size();
        if (!additions.isEmpty()) {
            customContracts.addAll(additions);
            try { saveCustomContracts(); worker.submit(this::poll); }
            catch (IOException ex) {
                customContracts.removeAll(additions);
                JOptionPane.showMessageDialog(this, "保存自选合约失败：" + ex.getMessage());
                return;
            }
        }
        String result = "新增 " + additions.size() + " 个；重复 " + duplicates + " 个；无效 " + invalid + " 个；超出上限 " + overLimit + " 个。";
        append("批量导入完成：" + result);
        JOptionPane.showMessageDialog(this, result + (additions.isEmpty() ? "" : "\n已保存到本机，行情正在刷新。"), "批量导入结果", JOptionPane.INFORMATION_MESSAGE);
    }

    void removeCustomContract() {
        int selected = tokens.getSelectedRow();
        if (selected < 0) { JOptionPane.showMessageDialog(this, "先选中要删除的自选项目。"); return; }
        String address = str(tokenModel.getValueAt(tokens.convertRowIndexToModel(selected), 13)).toLowerCase(Locale.ROOT);
        if (!customContracts.remove(address)) { JOptionPane.showMessageDialog(this, "这个项目不在自选合约列表中。"); return; }
        try { saveCustomContracts(); worker.submit(this::poll); append("已删除自选合约 " + shortAddress(address)); }
        catch (IOException ex) { customContracts.add(address); append("删除自选合约失败：" + ex.getMessage()); }
    }

    void startMonitoring() {
        Settings s;
        try { s = settings(); } catch (Exception e) { JOptionPane.showMessageDialog(this, "参数错误：" + e.getMessage()); return; }
        active = s;
        history.clear();
        lastAlert.clear();
        task = worker.scheduleWithFixedDelay(this::poll, 0, s.interval(), TimeUnit.SECONDS);
        start.setEnabled(false);
        stop.setEnabled(true);
        append("监控已启动。首次采样建立价格、池深度与持有人数基准；跌幅区间上限：" + (s.maxDrop() > 0 ? s.maxDrop() + "%" : "未限制") + "。");
        if (autoLinkAnomalyBox.isSelected()) startAnomalyMonitoring();
    }

    void stopMonitoring() {
        if (task != null) task.cancel(false);
        task = null;
        active = null;
        start.setEnabled(true);
        stop.setEnabled(false);
        if (autoLinkAnomalyBox.isSelected()) stopAnomalyMonitoring();
        append("监控已停止。");
    }

    void refreshAmplitudeColumn() {
        long now = System.currentTimeMillis();
        for (int row = 0; row < tokenModel.getRowCount(); row++) {
            String key = str(tokenModel.getValueAt(row, 13)).toLowerCase(Locale.ROOT);
            Map<?, ?> t = lastTokens.get(key);
            if (t == null) continue;
            double amp = tableAmplitudeValue(t, key, now);
            tokenModel.setValueAt(new NumericCell(amp, Double.isNaN(amp) ? "积累中" : String.format(Locale.ROOT, "%.2f%%", amp)), row, 5);
        }
        tokens.repaint();
        favoriteTokens.repaint();
    }

    double sampledAmplitude(String key, long now, long windowMs) {
        Deque<Sample> samples = history.get(key);
        if (samples == null || samples.size() < 2) return Double.NaN;
        double low = Double.POSITIVE_INFINITY, high = 0;
        int count = 0;
        for (Sample s : samples) {
            if (now - s.time() <= windowMs && s.price() > 0) {
                low = Math.min(low, s.price());
                high = Math.max(high, s.price());
                count++;
            }
        }
        if (count < 2 || !(low > 0) || high < low) return Double.NaN;
        return 100.0 * (high - low) / low;
    }

    double tableAmplitudeValue(Map<?, ?> t, String key, long now) {
        int mode = ampMode.getSelectedIndex();
        if (mode == 1) return sampledAmplitude(key, now, 3600_000L);
        if (mode == 2) return sampledAmplitude(key, now, 600_000L);
        // Mode 0: 24h / live combined amplitude
        double price = num(t.get("price"));
        double lo24 = num(t.get("priceLow24h")), hi24 = num(t.get("priceHigh24h"));
        double samp1h = sampledAmplitude(key, now, 3600_000L);
        if (lo24 > 0 && hi24 >= lo24) {
            double effLo = price > 0 ? Math.min(lo24, price) : lo24;
            double effHi = price > 0 ? Math.max(hi24, price) : hi24;
            double amp24 = 100.0 * (effHi - effLo) / effLo;
            return Double.isFinite(samp1h) ? Math.max(amp24, samp1h) : amp24;
        }
        return samp1h;
    }

    void poll() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(URL)).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json").header("User-Agent", "Mozilla/5.0 AlphaBSCMonitor/4.6").GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode());
            Map<?, ?> body = map(new Json(res.body()).parse());
            if (!"000000".equals(String.valueOf(body.get("code"))) || !(body.get("data") instanceof List<?> raw))
                throw new IOException("接口返回错误：" + body.get("message"));

            List<Map<?, ?>> bsc = new ArrayList<>();
            for (Object item : raw) {
                Map<?, ?> t = map(item);
                if ("56".equals(str(t.get("chainId"))) && !Boolean.TRUE.equals(t.get("offline")) && !stockToken(t)) bsc.add(t);
            }
            Set<String> alphaAddresses = new HashSet<>();
            for (Map<?, ?> token : bsc) alphaAddresses.add(str(token.get("contractAddress")).toLowerCase(Locale.ROOT));
            int alphaCount = bsc.size();

            Map<String, Map<String, Object>> customQuotes = Map.of();
            if (!customContracts.isEmpty()) {
                try { customQuotes = MarketExtras.customQuotes(customContracts); }
                catch (Exception ex) { append("自选币行情读取失败：" + ex.getMessage()); }
            }
            for (String address : customContracts) {
                if (!alphaAddresses.contains(address)) {
                    Map<String, Object> quote = customQuotes.get(address);
                    if (quote == null) {
                        quote = new HashMap<>();
                        quote.put("contractAddress", address);
                        quote.put("symbol", shortAddress(address));
                        quote.put("name", "暂无 DEX 报价");
                        quote.put("source", "DEX Screener");
                    }
                    bsc.add(quote);
                }
            }

            List<String> inspect = new ArrayList<>();
            long checkedAt = System.currentTimeMillis();
            List<Map<?, ?>> inspectOrder = new ArrayList<>(bsc);
            inspectOrder.sort(Comparator.comparingInt(token -> customContracts.contains(str(token.get("contractAddress")).toLowerCase(Locale.ROOT)) ? 0 : 1));
            for (Map<?, ?> token : inspectOrder) {
                String address = str(token.get("contractAddress")).toLowerCase(Locale.ROOT);
                if (!address.matches("0x[0-9a-f]{40}")) continue;
                if (checkedAt - mintChecked.getOrDefault(address, 0L) >= 86_400_000L) inspect.add(address);
                if (inspect.size() == 20) break;
            }
            if (!inspect.isEmpty()) {
                for (String address : inspect) mintChecked.put(address, checkedAt - 86_100_000L);
                riskWorker.submit(() -> scanMint(inspect));
            }

            long now = System.currentTimeMillis();
            Settings s = active;
            lastTokens.clear();
            for (Map<?, ?> token : bsc) lastTokens.put(str(token.get("contractAddress")).toLowerCase(Locale.ROOT), token);
            if (s != null) {
                for (Map<?, ?> t : bsc) check(t, now, s);
            } else {
                // Even when passive refreshing, record samples lightly so amplitude & 1h change warm up
                for (Map<?, ?> t : bsc) recordPassiveSample(t, now);
            }
            for (Map<?, ?> t : bsc) checkLimit(t);

            List<Map<?, ?>> byCap = new ArrayList<>(bsc.subList(0, alphaCount));
            byCap.sort(Comparator.comparingDouble((Map<?, ?> t) -> num(t.get("marketCap"))).reversed());
            Map<String, Integer> ranks = new HashMap<>();
            for (int i = 0; i < byCap.size(); i++) {
                if (num(byCap.get(i).get("marketCap")) > 0)
                    ranks.put(str(byCap.get(i).get("contractAddress")).toLowerCase(Locale.ROOT), i + 1);
            }

            SwingUtilities.invokeLater(() -> {
                tokenModel.setRowCount(0);
                for (Map<?, ?> t : bsc) {
                    double price = num(t.get("price")), day = num(t.get("percentChange24h"));
                    double cap = num(t.get("marketCap")), fdvVal = num(t.get("fdv")), liq = num(t.get("liquidity")), vol = num(t.get("volume24h"));
                    double circPct = (cap > 0 && fdvVal > 0) ? Math.min(100.0, 100.0 * cap / fdvVal) : Double.NaN;
                    double turnover = (liq > 0 && vol >= 0) ? vol / liq : Double.NaN;
                    double hour = hourChangeValue(t, now);
                    String address = str(t.get("contractAddress"));
                    String key = address.toLowerCase(Locale.ROOT);
                    double amp = tableAmplitudeValue(t, key, now);

                    Double oldPrice = displayedPrices.put(key, price);
                    if (oldPrice != null && oldPrice > 0 && price > 0 && !priceText(oldPrice).equals(priceText(price)))
                        priceMotions.put(key, new PriceMotion(priceText(oldPrice), priceText(price), System.nanoTime(), price >= oldPrice ? 1 : -1));
                    Integer rank = ranks.get(key);
                    tokenModel.addRow(new Object[]{
                        new NumericCell(rank == null ? Double.NaN : rank, rank == null ? "—" : String.valueOf(rank)),
                        str(t.get("symbol")),
                        new NumericCell(price > 0 ? price : Double.NaN, priceText(price)),
                        new NumericCell(hour, Double.isNaN(hour) ? "积累中" : percentText(hour)),
                        new NumericCell(day, percentText(day)),
                        new NumericCell(amp, Double.isNaN(amp) ? "积累中" : String.format(Locale.ROOT, "%.2f%%", amp)),
                        new NumericCell(cap > 0 ? cap : Double.NaN, cap > 0 ? compact(cap) : "—"),
                        new NumericCell(circPct, Double.isNaN(circPct) ? "—" : String.format(Locale.ROOT, "%.1f%%", circPct)),
                        new NumericCell(liq, compact(liq)),
                        new NumericCell(vol, compact(vol)),
                        new NumericCell(turnover, Double.isNaN(turnover) ? "—" : String.format(Locale.ROOT, "%.2fx", turnover)),
                        mintStatuses.getOrDefault(key, "? 待核验"),
                        shortAddress(address),
                        address
                    });
                }
                if (!priceMotions.isEmpty()) priceTimer.start();
                for (Map.Entry<String, DetailFrame> entry : detailWindows.entrySet()) {
                    Map<?, ?> token = lastTokens.get(entry.getKey());
                    if (token != null) entry.getValue().refresh(token, String.valueOf(ranks.getOrDefault(entry.getKey(), 0)));
                }
                status.setText("  已更新 · Alpha " + alphaCount + " · 自选 " + (bsc.size() - alphaCount) + " · " + LocalTime.now().format(CLOCK));
            });
        } catch (Exception e) {
            append("连接失败：" + e.getMessage());
            SwingUtilities.invokeLater(() -> status.setText("  连接失败 · " + e.getMessage()));
        }
    }

    void recordPassiveSample(Map<?, ?> t, long now) {
        String address = str(t.get("contractAddress")).toLowerCase(Locale.ROOT);
        double price = num(t.get("price"));
        if (!address.startsWith("0x") || price <= 0 || !Double.isFinite(price)) return;
        Deque<Sample> samples = history.computeIfAbsent(address, k -> new ConcurrentLinkedDeque<>());
        while (!samples.isEmpty() && now - samples.peekFirst().time() > 3600_000L) samples.pollFirst();
        Sample last = samples.peekLast();
        if (last == null || now - last.time() >= 8_000L) {
            samples.addLast(new Sample(now, price, num(t.get("liquidity")), num(t.get("holders"))));
        }
    }

    void scanMint(List<String> addresses) {
        try {
            Map<String, String> statuses = MarketExtras.mintStatuses(addresses);
            long now = System.currentTimeMillis();
            mintStatuses.putAll(statuses);
            for (String address : addresses)
                mintChecked.put(address, "? 待核验".equals(statuses.get(address)) ? now - 86_400_000L + 600_000L : now);
            SwingUtilities.invokeLater(() -> {
                for (int row = 0; row < tokenModel.getRowCount(); row++) {
                    String address = str(tokenModel.getValueAt(row, 13)).toLowerCase(Locale.ROOT);
                    String verdict = statuses.get(address);
                    if (verdict != null) tokenModel.setValueAt(verdict, row, 11);
                }
            });
        } catch (Exception ex) { append("安全/增发筛查暂不可用：" + ex.getMessage()); }
    }

    void check(Map<?, ?> t, long now, Settings s) {
        String address = str(t.get("contractAddress")).toLowerCase(Locale.ROOT);
        double price = num(t.get("price")), curLiq = num(t.get("liquidity"));
        if (!address.startsWith("0x") || price <= 0 || !Double.isFinite(price)) return;
        String symbol = str(t.get("symbol"));

        Deque<Sample> samples = history.computeIfAbsent(address, k -> new ConcurrentLinkedDeque<>());
        while (!samples.isEmpty() && now - samples.peekFirst().time() > 3600_000L) samples.pollFirst();

        double prevMaxLiq = 0;
        for (Sample sp : samples) prevMaxLiq = Math.max(prevMaxLiq, sp.liquidity());
        boolean liqCollapsed = prevMaxLiq > 20_000 && curLiq > 0 && curLiq < prevMaxLiq * 0.30;

        Sample previous = samples.peekLast();
        if (s.instantDrop() > 0 && previous != null && previous.price() > 0 && now - previous.time() <= Math.min(120_000L, s.interval() * 2_500L)) {
            double instant = 100 * (1 - price / previous.price());
            String key = address + ":instant";
            if (instant >= s.instantDrop() && now - lastAlert.getOrDefault(key, 0L) >= 60_000L) {
                lastAlert.put(key, now);
                handleDropCandidate(t, address, symbol, "瞬时", previous.price(), price, instant, liqCollapsed, now, s);
            }
        }

        for (int i = 0; i < WINDOWS.length; i++) {
            if (s.drops()[i] <= 0) continue;
            if (samples.isEmpty() || now - samples.peekFirst().time() < (WINDOWS[i] - s.interval()) * 1000L) continue;
            double high = 0;
            for (Sample sample : samples) {
                if (now - sample.time() <= WINDOWS[i] * 1000L && now - sample.time() >= s.interval() * 800L)
                    high = Math.max(high, sample.price());
            }
            if (high <= 0) continue;
            double pct = 100 * (1 - price / high);
            String key = address + ":" + WINDOWS[i];
            if (pct >= s.drops()[i] && now - lastAlert.getOrDefault(key, 0L) >= WINDOWS[i] * 1000L) {
                lastAlert.put(key, now);
                handleDropCandidate(t, address, symbol, WINDOW_NAMES[i], high, price, pct, liqCollapsed, now, s);
            }
        }

        // Check Right-Side Volume Momentum Breakout Alert (右侧放量拉升预警，过滤缩量假拉)
        if (s.pumpAlert() > 0 && !samples.isEmpty()) {
            double low10m = Double.POSITIVE_INFINITY;
            for (Sample sp : samples) {
                if (now - sp.time() <= 600_000L && sp.price() > 0) low10m = Math.min(low10m, sp.price());
            }
            double vol24 = num(t.get("volume24h"));
            double turnover = curLiq > 0 ? vol24 / curLiq : 0;
            if (Double.isFinite(low10m) && low10m > 0 && price > low10m && curLiq >= s.liquidity() && turnover >= 1.0) {
                double gainPct = 100.0 * (price - low10m) / low10m;
                String pumpKey = address + ":pump10m";
                if (gainPct >= s.pumpAlert() && now - lastAlert.getOrDefault(pumpKey, 0L) >= 300_000L) {
                    lastAlert.put(pumpKey, now);
                    Double alphaCustody = anomalyMonitor.cachedAlphaCustodyPercent(address);
                    String custodyNote = alphaCustody != null && alphaCustody > 0
                        ? String.format(Locale.ROOT, " · 币安Alpha仓 %.2f%%", alphaCustody) : "";
                    String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    String pctText = String.format(Locale.ROOT, "+%.2f%%", gainPct);
                    String desc = String.format(Locale.ROOT, "10m放量拉升 · 换手 %.1fx%s", turnover, custodyNote);
                    SwingUtilities.invokeLater(() -> alertModel.insertRow(0, new Object[]{
                        time, symbol, "🚀放量拉升", new NumericCell(gainPct, pctText), desc, new NumericCell(price, priceText(price)), address
                    }));
                    append("放量拉升告警：" + symbol + " 10m 涨 " + pctText + "（$" + priceText(low10m) + " -> $" + priceText(price) + "）；" + desc);
                    saveEvent(time, symbol, address, low10m, price, gainPct, "放量拉升:" + desc);
                    notifySystem("🚀 放量拉升 · " + symbol, "10m 涨 " + pctText + " · " + desc);
                }
            }
        }

        // Check Range Amplitude Alert (区间振幅告警)
        if (s.ampAlert() > 0 && !samples.isEmpty()) {
            double low = price, high = price;
            for (Sample sp : samples) {
                if (now - sp.time() <= 3600_000L && sp.price() > 0) {
                    low = Math.min(low, sp.price());
                    high = Math.max(high, sp.price());
                }
            }
            if (low > 0 && high > low) {
                double amp = 100.0 * (high - low) / low;
                String ampKey = address + ":amp";
                if (amp >= s.ampAlert() && now - lastAlert.getOrDefault(ampKey, 0L) >= 300_000L) {
                    lastAlert.put(ampKey, now);
                    String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    String pctText = String.format(Locale.ROOT, "%.2f%%", amp);
                    String desc = "区间振幅达标（低 $" + priceText(low) + " ~ 高 $" + priceText(high) + "）";
                    SwingUtilities.invokeLater(() -> alertModel.insertRow(0, new Object[]{
                        time, symbol, "区间振幅", new NumericCell(amp, pctText), desc, new NumericCell(price, priceText(price)), address
                    }));
                    append("区间振幅告警：" + symbol + " 振幅 " + pctText + "；" + desc);
                    saveEvent(time, symbol, address, low, price, amp, "区间振幅:" + desc);
                    notifySystem("区间振幅告警 · " + symbol, "窗口振幅达 " + pctText + "，现价 $" + priceText(price));
                }
            }
        }

        // Check Custom Price Channel (详情页上下轨突破提醒)
        PriceChannel channel = priceChannels.get(address);
        if (channel != null) {
            if (channel.lower() != null && price <= channel.lower() && now - lastAlert.getOrDefault(address + ":chLow", 0L) >= 180_000L) {
                lastAlert.put(address + ":chLow", now);
                String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                String desc = "跌破设定下沿 $" + priceText(channel.lower());
                SwingUtilities.invokeLater(() -> alertModel.insertRow(0, new Object[]{
                    time, symbol, "区间下沿", new NumericCell(0, "≤下沿"), desc, new NumericCell(price, priceText(price)), address
                }));
                append("价格区间提醒：" + symbol + " 现价 $" + priceText(price) + " " + desc);
                notifySystem("跌破区间下沿 · " + symbol, "现价 $" + priceText(price) + " 已触及下沿 $" + priceText(channel.lower()));
            }
            if (channel.upper() != null && price >= channel.upper() && now - lastAlert.getOrDefault(address + ":chHigh", 0L) >= 180_000L) {
                lastAlert.put(address + ":chHigh", now);
                String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                String desc = "突破设定上沿 $" + priceText(channel.upper());
                SwingUtilities.invokeLater(() -> alertModel.insertRow(0, new Object[]{
                    time, symbol, "区间上沿", new NumericCell(0, "≥上沿"), desc, new NumericCell(price, priceText(price)), address
                }));
                append("价格区间提醒：" + symbol + " 现价 $" + priceText(price) + " " + desc);
                notifySystem("突破区间上沿 · " + symbol, "现价 $" + priceText(price) + " 已触及上沿 $" + priceText(channel.upper()));
            }
        }

        // Check All-Market Holder Count Surge / Drop (全市场持有人数骤变)
        double curHolders = num(t.get("holders"));
        if (curHolders >= 100 && !samples.isEmpty()) {
            Sample refH = null;
            for (Sample sp : samples) {
                if (now - sp.time() <= 1800_000L && sp.holders() >= 100) { refH = sp; break; }
            }
            if (refH != null) {
                double deltaH = curHolders - refH.holders();
                double pctH = 100.0 * deltaH / refH.holders();
                if (pctH >= 5.0 && deltaH >= 50 && now - lastAlert.getOrDefault(address + ":hSurge", 0L) >= 900_000L) {
                    lastAlert.put(address + ":hSurge", now);
                    String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    PositionAnomalyMonitor.AnomalyEvent ev = new PositionAnomalyMonitor.AnomalyEvent(
                        time, symbol, address, "持有人数激增",
                        String.format(Locale.ROOT, "+%.0f (+%.1f%%)", deltaH, pctH),
                        String.format(Locale.ROOT, "短时持有人数由 %,.0f 激增至 %,.0f（净增 %.0f 人，+%.1f%%）", refH.holders(), curHolders, deltaH, pctH),
                        address
                    );
                    anomalyMonitor.persistEvent(ev);
                    SwingUtilities.invokeLater(() -> pushAnomalyEventToUi(ev));
                } else if (pctH <= -3.0 && deltaH <= -30 && now - lastAlert.getOrDefault(address + ":hDrop", 0L) >= 900_000L) {
                    lastAlert.put(address + ":hDrop", now);
                    String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    PositionAnomalyMonitor.AnomalyEvent ev = new PositionAnomalyMonitor.AnomalyEvent(
                        time, symbol, address, "持有人数骤减",
                        String.format(Locale.ROOT, "%.0f (%.1f%%)", deltaH, pctH),
                        String.format(Locale.ROOT, "短时持有人数由 %,.0f 骤降至 %,.0f（减少 %.0f 人，%.1f%%）", refH.holders(), curHolders, Math.abs(deltaH), pctH),
                        address
                    );
                    anomalyMonitor.persistEvent(ev);
                    SwingUtilities.invokeLater(() -> pushAnomalyEventToUi(ev));
                }
            }
        }

        samples.addLast(new Sample(now, price, curLiq, curHolders));
    }

    void handleDropCandidate(Map<?, ?> t, String address, String symbol, String period,
                             double refPrice, double price, double dropPct, boolean liqCollapsed, long now, Settings s) {
        String verdict;
        boolean eligible = false;
        if (s.maxDrop() > 0 && dropPct > s.maxDrop()) {
            verdict = String.format(Locale.ROOT, "拦截：超出最大跌幅上限 %.1f%%（疑似归零/断流）", s.maxDrop());
        } else if (liqCollapsed) {
            verdict = "拦截：流动性骤降 >70%（疑似撤池 Rug）";
        } else if (num(t.get("liquidity")) < s.liquidity() || num(t.get("volume24h")) < s.volume() || Boolean.TRUE.equals(t.get("offsell"))) {
            verdict = "拦截：流动性/成交额不足或卖出受限";
        } else {
            // Cross-verify against DEX Screener real BSC pool + V4 Singleton Vaults (PancakeV4 / UniswapV4)
            if (!t.containsKey("source")) {
                MarketExtras.DexCheck dex = MarketExtras.checkDexPool(address);
                double reqPoolDepth = Math.min(s.liquidity() * 0.25, 10_000);
                if (!dex.found() || dex.liquidityUsd() < reqPoolDepth) {
                    String endpoint = new String(rpc.getPassword()).trim();
                    if (endpoint.isEmpty()) endpoint = savedRpc;
                    double v4TokenVal = anomalyMonitor.queryV4VaultTokenValueUsd(address, price, endpoint);
                    if (v4TokenVal >= Math.max(8_000, reqPoolDepth * 0.5)) {
                        verdict = "V4单例深池已核验（金库锁仓 $" + compact(v4TokenVal) + "）";
                        eligible = true;
                    } else {
                        verdict = "拦截：DEX与V4金库池深度均不足 ($" + compact(Math.max(dex.liquidityUsd(), v4TokenVal)) + ")";
                    }
                } else if (dex.priceUsd() > price * 1.25) {
                    verdict = "预警：Alpha 疑似假摔（DEX 实盘价 $" + priceText(dex.priceUsd()) + "）";
                } else {
                    verdict = "DEX 已核验（池 $" + compact(dex.liquidityUsd()) + "）· 待链上确认";
                    eligible = true;
                }
            } else {
                verdict = "DEX 自选达标 · 待链上确认";
                eligible = true;
            }
        }

        String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String percent = String.format(Locale.ROOT, "%.2f%%", dropPct);
        String finalVerdict = verdict;
        SwingUtilities.invokeLater(() -> alertModel.insertRow(0, new Object[]{
            time, symbol, period, new NumericCell(dropPct, percent), finalVerdict, new NumericCell(price, priceText(price)), address
        }));
        append(period + "跌幅告警：" + symbol + " 跌 " + percent + "（$" + priceText(refPrice) + " -> $" + priceText(price) + "）；" + verdict);
        saveEvent(time, symbol, address, refPrice, price, dropPct, period + ":" + verdict);
        notifySystem(period + "暴跌告警 · " + symbol, "跌幅 " + percent + " · " + verdict);

        if (eligible && autoBuyEnabled && active != null) {
            tryBuy(t, address, symbol, price, now);
        }
    }

    Path costFile(String wallet, String address) {
        return detailData.resolve("cost-" + wallet.toLowerCase(Locale.ROOT) + "-" + address.toLowerCase(Locale.ROOT) + ".txt");
    }

    synchronized boolean canSpendDaily(double amount) {
        double limit = ((Number) dayLimit.getValue()).doubleValue();
        return Double.isFinite(amount) && amount > 0 && amount <= limit && spentToday + amount <= limit;
    }

    synchronized boolean reserveDaily(double amount) {
        if (!canSpendDaily(amount)) return false;
        spentToday += amount;
        return true;
    }

    synchronized void releaseDaily(double amount) {
        if (Double.isFinite(amount) && amount > 0) {
            spentToday = Math.max(0, spentToday - amount);
        }
    }

    void checkLimit(Map<?, ?> token) {
        String address = str(token.get("contractAddress")).toLowerCase(Locale.ROOT);
        LimitOrder order = limitOrders.get(address);
        if (order == null) return;
        double price = num(token.get("price"));
        if (price <= 0) return;
        boolean triggered = "买入".equals(order.side()) ? price <= order.target() : price >= order.target();
        if (!triggered || !limitOrders.remove(address, order)) return;

        ChainTrader connected = trader;
        String sym = str(token.get("symbol"));
        if (connected == null || !connected.address().equalsIgnoreCase(order.wallet())) {
            append("本地限价触发但钱包未连接，已取消：" + sym);
            return;
        }
        boolean reserved = false;
        try {
            int decimals = tokenDecimals(token, address, connected);
            double slip = ((Number) slippage.getValue()).doubleValue();
            MarketExtras.TokenSecurity sec = MarketExtras.inspectSecurity(address, false);
            if ("买入".equals(order.side())) {
                double maxTax = ((Number) maxTaxSpinner.getValue()).doubleValue();
                String blockReason = sec.tradeBlockReason(maxTax, blockMintableBox.isSelected());
                if (!blockReason.isEmpty()) throw new IllegalStateException(blockReason);
            }
            ChainTrader.Plan plan = "买入".equals(order.side())
                ? connected.plan(address, decimals, order.amount(), price, 5, 3, slip, sec.hasTransferTax(), true)
                : connected.sellPlan(address, decimals, order.amount(), price, 5, 3, slip, sec.hasTransferTax());
            if ("买入".equals(order.side()) && plan.executedPriceUsd() > order.target())
                throw new IllegalStateException("链上买入单价高于限价目标");
            if ("卖出".equals(order.side()) && plan.executedPriceUsd() < order.target())
                throw new IllegalStateException("链上卖出单价低于限价目标");
            if ("买入".equals(order.side())) {
                if (!reserveDaily(order.amount().doubleValue())) throw new IllegalStateException("今日买入额度不足");
                reserved = true;
            }
            ChainTrader.ExecutionResult exec = "买入".equals(order.side())
                ? connected.buyWithReceipt(plan)
                : connected.sellWithReceipt(plan);
            if ("REVERTED".equals(exec.status())) {
                if (reserved) { releaseDaily(order.amount().doubleValue()); reserved = false; }
                recordTradeSafe(address, sym, 0, "LIMIT_REVERTED:" + exec.swapHash());
                throw new IllegalStateException("链上回滚（Reverted），额度已退回：" + shortAddress(exec.swapHash()));
            }
            if ("买入".equals(order.side())) {
                if ("CONFIRMED".equals(exec.status())) {
                    recordTradeSafe(address, sym, order.amount().doubleValue(), "LIMIT_CONFIRMED:" + exec.swapHash());
                } else {
                    pendingSwaps.put(exec.swapHash(), new PendingSwap(address, sym, decimals, order.amount().doubleValue(), exec.swapHash(), exec.approveHash(), true, System.currentTimeMillis()));
                    recordTradeSafe(address, sym, order.amount().doubleValue(), "LIMIT_PENDING:" + exec.swapHash());
                }
                updateQuotaLabel();
            }
            append("本地限价" + order.side() + " [" + exec.status() + "]：" + sym + "；哈希 " + exec.swapHash());
            notifySystem("本地限价" + order.side() + "已执行", sym + " · 状态 " + exec.status());
        } catch (Exception ex) {
            if (reserved) { releaseDaily(order.amount().doubleValue()); updateQuotaLabel(); }
            append("本地限价触发后未成交：" + sym + "；" + ex.getMessage() + "；订单已取消。");
        }
    }

    void tryBuy(Map<?, ?> token, String address, String symbol, double alphaPrice, long now) {
        long gen = tradeGeneration;
        ChainTrader connected = trader;
        if (connected == null) { append("跳过买入：钱包未连接。"); return; }
        if (traded.containsKey(address) || !inFlightBuys.add(address)) { append("跳过买入：今日已执行或正在处理该项目。"); return; }

        double amount = ((Number) buyAmount.getValue()).doubleValue();
        double slip = ((Number) slippage.getValue()).doubleValue();
        double maxTax = ((Number) maxTaxSpinner.getValue()).doubleValue();
        boolean blockMint = blockMintableBox.isSelected();

        boolean reserved = false;
        try {
            if (slip <= 0 || slip > 2 || !canSpendDaily(amount)) {
                append("跳过买入：单笔金额超今日剩余额度或滑点设置无效。");
                return;
            }
            // 1. Pre-trade GoPlus Honeypot / Tax / Mintable Gate
            MarketExtras.TokenSecurity sec = MarketExtras.inspectSecurity(address, false);
            String riskBlock = sec.tradeBlockReason(maxTax, blockMint);
            if (!riskBlock.isEmpty()) {
                append("风控拦截自动买入：" + symbol + "；" + riskBlock);
                return;
            }
            // 2. Build on-chain PancakeSwap V2/V3 plan + verify reverse exit pool & round-trip loss
            int decimals = tokenDecimals(token, address, connected);
            ChainTrader.Plan plan = connected.plan(address, decimals, BigDecimal.valueOf(amount), alphaPrice, 5, 3, slip, sec.hasTransferTax(), true);
            if (gen != tradeGeneration || !autoBuyEnabled || trader != connected) {
                append("自动买入已在发送前被紧急停止或中断：" + symbol);
                return;
            }
            // 3. Reserve quota only right before broadcast
            if (!reserveDaily(amount)) {
                append("跳过买入：今日剩余额度不足。");
                return;
            }
            reserved = true;
            updateQuotaLabel();

            ChainTrader.ExecutionResult exec = connected.buyWithReceipt(plan);
            if ("REVERTED".equals(exec.status())) {
                releaseDaily(amount);
                reserved = false;
                updateQuotaLabel();
                recordTradeSafe(address, symbol, 0, "AUTO_REVERTED:" + exec.swapHash());
                append("自动买入链上回滚（status=0x0），今日额度已自动退回：" + symbol + "；哈希 " + exec.swapHash());
                return;
            }

            traded.put(address, now);
            if ("CONFIRMED".equals(exec.status())) {
                BigDecimal got = new BigDecimal(exec.receivedRaw()).movePointLeft(decimals);
                recordTradeSafe(address, symbol, amount, "AUTO_CONFIRMED:" + exec.swapHash()
                    + (exec.approveHash().isEmpty() ? "" : ":approve=" + exec.approveHash())
                    + ":got=" + got.stripTrailingZeros().toPlainString());
                append("自动买入成交已确认：" + symbol + " · PancakeSwap " + plan.venue()
                    + " · 实收 " + got.stripTrailingZeros().toPlainString() + " 枚 · 哈希 " + exec.swapHash());
                notifySystem("自动买入已成交 · " + symbol, "花费 " + amount + " USDT，实收 " + got.stripTrailingZeros().toPlainString() + " 枚");
            } else {
                pendingSwaps.put(exec.swapHash(), new PendingSwap(address, symbol, decimals, amount, exec.swapHash(), exec.approveHash(), true, now));
                recordTradeSafe(address, symbol, amount, "AUTO_PENDING:" + exec.swapHash());
                append("自动买入已广播（待区块确认）：" + symbol + " · 哈希 " + exec.swapHash());
                notifySystem("自动买入已发送 · " + symbol, "等待链上回执确认，哈希 " + shortAddress(exec.swapHash()));
            }
            updateQuotaLabel();
            marketWorker.submit(this::refreshWalletBalances);
        } catch (Exception ex) {
            if (reserved) {
                releaseDaily(amount);
                updateQuotaLabel();
            }
            recordTradeSafe(address, symbol, 0, "AUTO_SKIPPED:" + ex.getMessage());
            append("自动买入未执行（额度未扣减）：" + symbol + "；" + ex.getMessage());
        } finally {
            inFlightBuys.remove(address);
        }
    }

    void loadTradeLedger() {
        if (!Files.exists(tradeFile)) return;
        try {
            String today = LocalDate.now().toString();
            for (String line : Files.readAllLines(tradeFile, StandardCharsets.UTF_8)) {
                String[] parts = line.split(",", 5);
                if (parts.length >= 5 && parts[0].equals(today)) {
                    double amt = Double.parseDouble(parts[3]);
                    String state = parts[4];
                    spentToday = Math.max(0, spentToday + amt);
                    if (state.startsWith("REFUNDED")) {
                        traded.remove(parts[1]);
                    } else if (amt > 0 && !state.startsWith("AUTO_SKIPPED") && !state.startsWith("FAILED")) {
                        traded.put(parts[1], System.currentTimeMillis());
                    }
                }
            }
        } catch (Exception e) {
            append("交易账本读取异常；真实自动交易保持关闭。");
            live.setEnabled(false);
        }
    }

    void recordTradeSafe(String address, String symbol, double amount, String state) {
        try { recordTradeAttempt(address, symbol, amount, state); }
        catch (IOException writeError) { append("本地交易账本写入失败：" + writeError.getMessage()); }
    }

    synchronized void recordTradeAttempt(String address, String symbol, double amount, String state) throws IOException {
        Files.createDirectories(tradeFile.getParent());
        String cleanState = state == null ? "" : state.replace(",", ";").replace("\n", " ").replace("\r", " ");
        Files.writeString(tradeFile,
            LocalDate.now() + "," + address + "," + symbol.replace(",", "_") + "," + amount + "," + cleanState + "\n",
            StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    synchronized void saveEvent(String time, String symbol, String address, double high, double price, double pct, String result) {
        try {
            Files.createDirectories(eventFile.getParent());
            boolean fresh = !Files.exists(eventFile);
            try (BufferedWriter out = Files.newBufferedWriter(eventFile, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                if (fresh) out.write("time,symbol,contract,reference_price,observed_price,drop_or_amp_percent,status\n");
                out.write(csv(time) + "," + csv(symbol) + "," + csv(address) + "," + high + "," + price + "," + pct + "," + csv(result) + "\n");
            }
        } catch (IOException e) { append("保存告警失败：" + e.getMessage()); }
    }

    static String csv(String s) { return "\"" + s.replace("\"", "\"\"") + "\""; }
    static Map<?, ?> map(Object o) { if (o instanceof Map<?, ?> m) return m; throw new IllegalArgumentException("JSON 对象格式错误"); }
    static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    static double num(Object o) { try { return Double.parseDouble(str(o)); } catch (Exception e) { return 0; } }

    static int tokenDecimals(Map<?, ?> token, String address, ChainTrader connected) throws Exception {
        int chainValue = connected.decimals(address);
        String supplied = str(token.get("decimals"));
        if (!supplied.isEmpty() && Integer.parseInt(supplied) != chainValue)
            throw new IllegalStateException("行情精度与链上合约不一致，已阻止交易。");
        return chainValue;
    }

    static boolean stockToken(Map<?, ?> t) {
        return str(t.get("name")).toLowerCase(Locale.ROOT).endsWith("on")
            || str(t.get("symbol")).toLowerCase(Locale.ROOT).endsWith("on");
    }

    static String priceText(double x) {
        if (!Double.isFinite(x) || x <= 0) return "—";
        if (x < .00001) return String.format(Locale.ROOT, "%.3e", x);
        return String.format(Locale.ROOT, "%.5f", x);
    }

    static String compact(double x) {
        if (!Double.isFinite(x) || x < 0) return "—";
        if (x >= 1_000_000_000) return String.format(Locale.ROOT, "%.2fB", x / 1_000_000_000);
        if (x >= 1_000_000) return String.format(Locale.ROOT, "%.2fM", x / 1_000_000);
        if (x >= 1_000) return String.format(Locale.ROOT, "%.2fK", x / 1_000);
        return String.format(Locale.ROOT, "%.0f", x);
    }

    static String percentText(double x) { return String.format(Locale.ROOT, "%+.2f%%", x); }
    static String shortAddress(String address) { return address.length() <= 8 ? address : address.substring(0, 4) + "..." + address.substring(address.length() - 4); }

    static Color blend(Color base, Color tint, double strength) {
        double w = Math.max(0, Math.min(1, strength));
        return new Color(
            (int) Math.round(base.getRed() * (1 - w) + tint.getRed() * w),
            (int) Math.round(base.getGreen() * (1 - w) + tint.getGreen() * w),
            (int) Math.round(base.getBlue() * (1 - w) + tint.getBlue() * w)
        );
    }

    static Color amountBackground(Color base, double amount) {
        if (!Double.isFinite(amount) || amount < 500_000) return base;
        double depth = Math.min(1, Math.log10(amount / 500_000) / Math.log10(40));
        return blend(base, new Color(54, 153, 86), .16 + .42 * depth);
    }

    static Color changeBackground(Color base, double percent) {
        if (!Double.isFinite(percent) || percent == 0) return base;
        double depth = Math.min(1, Math.sqrt(Math.abs(percent) / 50));
        return blend(base, percent > 0 ? new Color(54, 153, 86) : new Color(214, 72, 72), .14 + .44 * depth);
    }

    static Color amplitudeBackground(Color base, double amp) {
        if (!Double.isFinite(amp) || amp < 15) return base;
        double depth = Math.min(1, Math.sqrt((amp - 15) / 120));
        return blend(base, new Color(230, 154, 40), .12 + .36 * depth);
    }

    static Color turnoverBackground(Color base, double turnover) {
        if (!Double.isFinite(turnover) || turnover < 5.0) return base;
        double depth = Math.min(1, Math.log10(turnover / 5.0) / Math.log10(20.0));
        return blend(base, new Color(26, 148, 168), .14 + .38 * depth);
    }

    final class TokenColorRenderer extends DefaultTableCellRenderer {
        PriceMotion motion;
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus, int viewRow, int viewColumn) {
            super.getTableCellRendererComponent(table, value, selected, focus, viewRow, viewColumn);
            setBorder(new EmptyBorder(0, 10, 0, 10));
            motion = null;
            int column = table.convertColumnIndexToModel(viewColumn);
            setHorizontalAlignment(column == 0 || (column >= 2 && column <= 10) ? SwingConstants.RIGHT : SwingConstants.LEFT);
            setFont(table.getFont());
            if (!selected) {
                setBackground(table.getBackground());
                setForeground(table.getForeground());
            }
            int row = table.convertRowIndexToModel(viewRow);
            String address = str(tokenModel.getValueAt(row, 13)).toLowerCase(Locale.ROOT);

            if (column == 12) {
                setToolTipText(address);
            } else if (column == 11) {
                MarketExtras.TokenSecurity sec = MarketExtras.cachedSecurity(address);
                setToolTipText(sec != null ? sec.summaryText() : "GoPlus 合约安全筛查；未知状态不能视为安全");
            } else if (column == 10) {
                setToolTipText("24h 换手倍数 = 24h成交额 / 池子流动性（≥10x 代表高频活跃主升浪资金盘，<0.5x 代表缩量轻盘）");
            } else if (column == 7) {
                setToolTipText("流通率 = 流通市值(MC) / 完全稀释估值(FDV)");
            } else if (column == 5) {
                double s1h = sampledAmplitude(address, System.currentTimeMillis(), 3600_000L);
                setToolTipText(Double.isFinite(s1h) ? String.format(Locale.ROOT, "客户端 1h 采样振幅：%.2f%%", s1h) : "区间幅度 = (区间最高 - 区间最低) / 区间最低");
            } else {
                setToolTipText(null);
            }

            if (column == 1 && favorites.contains(address)) setText("★  " + value);
            String valStr = str(value);
            if (column == 11 && valStr.startsWith("!")) {
                setText("❗ " + valStr.substring(1).trim());
                setForeground(RED_DANGER);
                setFont(getFont().deriveFont(Font.BOLD));
                if (!selected) setBackground(new Color(255, 231, 233));
                return this;
            }
            if (selected) return this;
            if (column == 2) {
                PriceMotion candidate = priceMotions.get(address);
                if (candidate != null && System.nanoTime() - candidate.started() < 450_000_000L) {
                    motion = candidate;
                    setText("");
                }
                return this;
            }
            Map<?, ?> token = lastTokens.get(address);
            if (token == null) return this;
            if (column == 3 && value instanceof NumericCell nc && Double.isFinite(nc.raw())) {
                setBackground(changeBackground(table.getBackground(), nc.raw()));
            } else if (column == 4) {
                setBackground(changeBackground(table.getBackground(), num(token.get("percentChange24h"))));
            } else if (column == 5 && value instanceof NumericCell nc && Double.isFinite(nc.raw())) {
                setBackground(amplitudeBackground(table.getBackground(), nc.raw()));
            } else if (column == 8) {
                setBackground(amountBackground(table.getBackground(), num(token.get("liquidity"))));
            } else if (column == 9) {
                setBackground(amountBackground(table.getBackground(), num(token.get("volume24h"))));
            } else if (column == 10 && value instanceof NumericCell nc && Double.isFinite(nc.raw())) {
                setBackground(turnoverBackground(table.getBackground(), nc.raw()));
            }
            return this;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            PriceMotion current = motion;
            if (current == null) return;
            Graphics2D draw = (Graphics2D) g.create();
            try {
                draw.setClip(0, 0, getWidth(), getHeight());
                draw.setColor(getForeground());
                draw.setFont(getFont());
                FontMetrics fm = draw.getFontMetrics();
                int baseline = (getHeight() + fm.getAscent() - fm.getDescent()) / 2;
                double progress = Math.min(1, (System.nanoTime() - current.started()) / 450_000_000.0);
                int shift = (int) (progress * getHeight());
                draw.drawString(current.from(), getWidth() - fm.stringWidth(current.from()) - 10, baseline - current.direction() * shift);
                draw.drawString(current.to(), getWidth() - fm.stringWidth(current.to()) - 10, baseline + current.direction() * (getHeight() - shift));
            } finally { draw.dispose(); }
        }
    }

    double hourChangeValue(Map<?, ?> t, long now) {
        Deque<Sample> samples = history.get(str(t.get("contractAddress")).toLowerCase(Locale.ROOT));
        if (samples == null || samples.isEmpty()) return Double.NaN;
        Sample reference = null;
        for (Sample sample : samples) {
            if (now - sample.time() >= 3540_000L) reference = sample;
            else break;
        }
        double price = num(t.get("price"));
        return reference == null || reference.price() <= 0 ? Double.NaN : 100 * (price / reference.price() - 1);
    }

    static String resolveUiFontName() {
        try {
            Set<String> available = new HashSet<>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()
            ));
            if (WalletVault.isWindows()) {
                for (String f : List.of("Microsoft YaHei UI", "Microsoft YaHei", "Segoe UI")) {
                    if (available.contains(f)) return f;
                }
            } else if (WalletVault.isMac()) {
                for (String f : List.of("PingFang SC", "Helvetica Neue")) {
                    if (available.contains(f)) return f;
                }
            }
        } catch (Throwable ignored) {}
        return "SansSerif";
    }

    static BufferedImage renderIconImage(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int pad = Math.max(1, size / 16);
        int box = size - pad * 2;
        int arc = Math.max(4, box / 4);
        g2.setColor(new Color(22, 28, 32));
        g2.fillRoundRect(pad, pad, box, box, arc, arc);
        int cx = size / 2, cy = size / 2, r = Math.max(4, (int) (box * 0.33));
        Polygon diamond = new Polygon(
            new int[]{cx, cx + r, cx, cx - r},
            new int[]{cy - r, cy, cy + r, cy},
            4
        );
        g2.setColor(new Color(16, 178, 132));
        g2.fillPolygon(diamond);
        int ir = Math.max(2, (int) (box * 0.14));
        Polygon inner = new Polygon(
            new int[]{cx, cx + ir, cx, cx - ir},
            new int[]{cy - ir, cy, cy + ir, cy},
            4
        );
        g2.setColor(Color.WHITE);
        g2.fillPolygon(inner);
        g2.dispose();
        return img;
    }

    static List<Image> createAppIcons() {
        List<Image> list = new ArrayList<>();
        try {
            for (int size : new int[]{16, 32, 64, 128, 256}) {
                list.add(renderIconImage(size));
            }
        } catch (Throwable ignored) {}
        return list;
    }

    static void exportPackagingIcons(Path outDir) throws Exception {
        Files.createDirectories(outDir);
        // 1. Export Windows .ico (256x256 PNG-compressed ICO)
        byte[] png256 = renderIconPngBytes(256);
        java.nio.ByteBuffer ico = java.nio.ByteBuffer.allocate(22 + png256.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ico.putShort((short) 0).putShort((short) 1).putShort((short) 1);
        ico.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0);
        ico.putShort((short) 1).putShort((short) 32);
        ico.putInt(png256.length).putInt(22);
        ico.put(png256);
        Files.write(outDir.resolve("AlphaDesk.ico"), ico.array());

        // 2. Export macOS Retina .icns directly in pure Java (zero iconutil dependency)
        String[] types = {"icp4", "icp5", "ic07", "ic08", "ic09", "ic10"};
        int[] sizes = {16, 32, 128, 256, 512, 1024};
        List<byte[]> chunks = new ArrayList<>();
        int totalLen = 8;
        for (int i = 0; i < types.length; i++) {
            byte[] png = (sizes[i] == 256) ? png256 : renderIconPngBytes(sizes[i]);
            byte[] tag = types[i].getBytes(StandardCharsets.US_ASCII);
            java.nio.ByteBuffer ch = java.nio.ByteBuffer.allocate(8 + png.length).order(java.nio.ByteOrder.BIG_ENDIAN);
            ch.put(tag).putInt(8 + png.length).put(png);
            chunks.add(ch.array());
            totalLen += 8 + png.length;
        }
        java.nio.ByteBuffer icns = java.nio.ByteBuffer.allocate(totalLen).order(java.nio.ByteOrder.BIG_ENDIAN);
        icns.put("icns".getBytes(StandardCharsets.US_ASCII)).putInt(totalLen);
        for (byte[] ch : chunks) icns.put(ch);
        Files.write(outDir.resolve("AlphaDesk.icns"), icns.array());
    }

    private static byte[] renderIconPngBytes(int size) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(renderIconImage(size), "png", buf);
        return buf.toByteArray();
    }

    static void configureCrossPlatformDefaults() {
        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");
        if (WalletVault.isWindows()) {
            try {
                Font base = new Font(UI_FONT_NAME, Font.PLAIN, 13);
                var keys = UIManager.getDefaults().keys();
                while (keys.hasMoreElements()) {
                    Object k = keys.nextElement();
                    if (UIManager.get(k) instanceof javax.swing.plaf.FontUIResource) {
                        UIManager.put(k, new javax.swing.plaf.FontUIResource(base));
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    static void exportPwaIcons(Path webDir) throws Exception {
        Files.createDirectories(webDir);
        for (int size : new int[]{180, 192, 512}) {
            BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2 = img.createGraphics();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(new Color(11, 14, 19));
            g2.fillRect(0, 0, size, size);
            int cx = size / 2, cy = size / 2, r = (int) (size * 0.34);
            g2.setColor(new Color(16, 185, 129));
            g2.fillPolygon(new Polygon(new int[]{cx, cx + r, cx, cx - r}, new int[]{cy - r, cy, cy + r, cy}, 4));
            int ir = (int) (size * 0.145);
            g2.setColor(new Color(240, 253, 248));
            g2.fillPolygon(new Polygon(new int[]{cx, cx + ir, cx, cx - ir}, new int[]{cy - ir, cy, cy + ir, cy}, 4));
            g2.dispose();
            String fileName = size == 180 ? "apple-touch-icon.png" : ("icon-" + size + ".png");
            javax.imageio.ImageIO.write(img, "png", webDir.resolve(fileName).toFile());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--export-icons".equals(args[0])) {
            System.setProperty("java.awt.headless", "true");
            exportPackagingIcons(Paths.get(args[1]));
            return;
        }
        if (args.length == 2 && "--export-pwa-icons".equals(args[0])) {
            System.setProperty("java.awt.headless", "true");
            exportPwaIcons(Paths.get(args[1]));
            return;
        }
        configureCrossPlatformDefaults();
        SwingUtilities.invokeLater(() -> new AlphaMonitor().setVisible(true));
    }

    static final class Json {
        final String s;
        int i;
        Json(String s) { this.s = s; }
        Object parse() { Object value = value(); ws(); if (i != s.length()) throw new IllegalArgumentException("JSON trailing data"); return value; }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        char next() { if (i >= s.length()) throw new IllegalArgumentException("JSON ended early"); return s.charAt(i++); }
        Object value() {
            ws();
            char c = next();
            if (c == '{') {
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws();
                    if (next() != '"') throw new IllegalArgumentException("JSON key");
                    String k = string();
                    ws();
                    if (next() != ':') throw new IllegalArgumentException("JSON colon");
                    m.put(k, value());
                    ws();
                    char end = next();
                    if (end == '}') return m;
                    if (end != ',') throw new IllegalArgumentException("JSON object");
                }
            }
            if (c == '[') {
                List<Object> a = new ArrayList<>();
                ws();
                if (s.charAt(i) == ']') { i++; return a; }
                while (true) {
                    a.add(value());
                    ws();
                    char end = next();
                    if (end == ']') return a;
                    if (end != ',') throw new IllegalArgumentException("JSON array");
                }
            }
            if (c == '"') return string();
            if (c == 't') { literal("rue"); return true; }
            if (c == 'f') { literal("alse"); return false; }
            if (c == 'n') { literal("ull"); return null; }
            int start = i - 1;
            while (i < s.length() && "0123456789+-.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (i == start) throw new IllegalArgumentException("JSON value");
            return s.substring(start, i);
        }
        void literal(String expected) { for (char c : expected.toCharArray()) if (next() != c) throw new IllegalArgumentException("JSON literal"); }
        String string() {
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') return b.toString();
                if (c == '\\') {
                    char e = next();
                    switch (e) {
                        case '"', '\\', '/' -> b.append(e);
                        case 'b' -> b.append('\b');
                        case 'f' -> b.append('\f');
                        case 'n' -> b.append('\n');
                        case 'r' -> b.append('\r');
                        case 't' -> b.append('\t');
                        case 'u' -> {
                            if (i + 4 > s.length()) throw new IllegalArgumentException("JSON unicode");
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> throw new IllegalArgumentException("JSON escape");
                    }
                } else b.append(c);
            }
        }
    }
}
