
import React, {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';

import {
  Activity,
  AlertCircle,
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Clock3,
  Command,
  Cpu,
  History,
  Layers,
  Loader2,
  Monitor,
  Moon,
  Power,
  RefreshCw,
  Search,
  Server,
  Shield,
  ShieldAlert,
  Sun,
  Terminal,
  Trash2,
  X,
  XCircle,
  MemoryStick,
  ListFilter,
} from 'lucide-react';

import { useTheme } from '../../context/ThemeContext';

import {
  getClients,
  getLatestMetrics,
  getRemoteCommands,
  getRemoteCommand,
  createRemoteCommand,
  requestProcessList,
  getProcessList,
  toDate,
} from '../../lib/api';

import type {
  LiveProcess,
  ClientInfo,
  LatestMetrics,
  ProcessMetric,
  RemoteCommandInfo,
  RemoteCommandStatus,
  RemoteCommandType,
} from '../../lib/api';

// ======================================================
// TYPES
// ======================================================

type CommandAction = {
  type: RemoteCommandType;
  title: string;
  description: string;
  icon: React.ElementType;
  danger: boolean;
};

type ProcessSortField = 'cpuUsage' | 'memoryUsage' | 'name';

// Một nhóm tiến trình cùng tên (ví dụ 30 tiến trình chrome).
type ProcessGroup = {
  key: string;
  name: string;
  members: ProcessRow[];
  cpuUsage: number;
  memoryUsage: number;
};

// Kết quả kết thúc của từng tiến trình trong hộp thoại xác nhận.
type KillStatus = 'sending' | 'waiting' | 'ok' | 'fail';

type KillItem = {
  pid: number;
  name: string;
  status: KillStatus;
  message: string;
};

type KillPhase = 'closed' | 'confirm' | 'running' | 'done';

const MAX_KILL_BATCH = 100;

const COMMAND_ACTIONS: CommandAction[] = [
  {
    type: 'RESTART',
    title: 'Khởi động lại máy',
    description: 'Yêu cầu Agent khởi động lại hệ điều hành Client.',
    icon: RefreshCw,
    danger: true,
  },
  {
    type: 'SHUTDOWN',
    title: 'Tắt máy tính',
    description: 'Yêu cầu Agent tắt hệ điều hành Client.',
    icon: Power,
    danger: true,
  },
  {
    type: 'KILL_PROCESS',
    title: 'Kết thúc tiến trình',
    description: 'Tích chọn một hoặc nhiều tiến trình ở bảng bên dưới rồi xác nhận.',
    icon: Trash2,
    danger: true,
  },
];

const STATUS_CONFIG: Record<
  RemoteCommandStatus,
  { label: string; color: string; lightColor: string }
> = {
  PENDING: {
    label: 'Đang chờ',
    color: 'bg-amber-500/10 text-amber-400 border-amber-500/20',
    lightColor: 'bg-amber-50 text-amber-700 border-amber-200',
  },
  SENT: {
    label: 'Đã gửi',
    color: 'bg-blue-500/10 text-blue-400 border-blue-500/20',
    lightColor: 'bg-blue-50 text-blue-700 border-blue-200',
  },
  RUNNING: {
    label: 'Đang thực thi',
    color: 'bg-violet-500/10 text-violet-400 border-violet-500/20',
    lightColor: 'bg-violet-50 text-violet-700 border-violet-200',
  },
  COMPLETED: {
    label: 'Thành công',
    color: 'bg-emerald-500/10 text-emerald-400 border-emerald-500/20',
    lightColor: 'bg-emerald-50 text-emerald-700 border-emerald-200',
  },
  FAILED: {
    label: 'Thất bại',
    color: 'bg-rose-500/10 text-rose-400 border-rose-500/20',
    lightColor: 'bg-rose-50 text-rose-700 border-rose-200',
  },
  TIMEOUT: {
    label: 'Quá thời gian',
    color: 'bg-orange-500/10 text-orange-400 border-orange-500/20',
    lightColor: 'bg-orange-50 text-orange-700 border-orange-200',
  },
};

// ======================================================
// FORMAT HELPERS
// ======================================================

function commandLabel(type: RemoteCommandType | string): string {
  switch (type) {
    case 'RESTART':
      return 'Khởi động lại';
    case 'SHUTDOWN':
      return 'Tắt máy';
    case 'KILL_PROCESS':
      return 'Kết thúc tiến trình';
    default:
      return type;
  }
}

// Tiến trình hiển thị: ProcessMetric + thông tin chi tiết (có khi lấy trực tiếp).
type ProcessRow = ProcessMetric & {
  parentPid?: number;
  user?: string | null;
  commandLine?: string;
  threads?: number;
  startTime?: number;
};

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

function formatBytes(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value) || value < 0) return '—';

  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let size = value;
  let unit = 0;

  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024;
    unit += 1;
  }

  return `${size >= 100 || unit === 0 ? size.toFixed(0) : size.toFixed(1)} ${units[unit]}`;
}

/**
 * Nhận diện vai trò của tiến trình trình duyệt từ dòng lệnh, giúp phân
 * biệt các tiến trình cùng tên (ví dụ chrome) trước khi chọn kết thúc.
 * Trả về chuỗi rỗng nếu không nhận diện được.
 */
function describeProcess(process: ProcessRow): string {
  const cmd = process.commandLine || '';
  const name = (process.name || '').toLowerCase();

  if (cmd.includes('--type=renderer')) {
    return cmd.includes('--extension-process')
      ? 'Tiện ích mở rộng'
      : 'Tab / iframe (renderer)';
  }
  if (cmd.includes('--type=gpu-process')) return 'GPU';
  if (cmd.includes('--type=utility')) return 'Dịch vụ phụ (utility)';
  if (cmd.includes('--type=zygote')) return 'Zygote (khởi tạo tiến trình)';
  if (cmd.includes('--type=')) return 'Tiến trình phụ của trình duyệt';

  if (cmd.includes('-contentproc')) {
    if (/\stab\s*$/.test(cmd)) return 'Tab (Firefox)';
    if (/\sgpu\s*$/.test(cmd)) return 'GPU (Firefox)';
    return 'Tiến trình phụ (Firefox)';
  }

  if (/(chrome|chromium|brave|msedge|vivaldi|opera)/.test(name)) {
    return 'Tiến trình chính (đóng = tắt cả trình duyệt)';
  }
  if (name.includes('firefox')) {
    return 'Tiến trình chính (đóng = tắt cả trình duyệt)';
  }

  return '';
}

// Lấy danh sách tiến trình TRỰC TIẾP từ Agent: gửi lệnh LIST_PROCESSES,
// chờ COMPLETED (kiểm tra mỗi 0,3 giây) rồi đọc dữ liệu.
async function fetchLiveProcesses(
  clientId: string
): Promise<ProcessRow[]> {
  const created = await requestProcessList(clientId);
  const deadline = Date.now() + 15000;

  while (Date.now() < deadline) {
    await sleep(300);

    const command = await getRemoteCommand(created.commandId);

    if (command.status === 'COMPLETED') {
      const list: LiveProcess[] = await getProcessList(created.commandId);

      return list.map((item) => ({
        pid: item.pid,
        name: item.name,
        cpuUsage: item.cpuUsage,
        memoryUsage: item.memoryUsage,
        status: item.state,
        parentPid: item.parentPid,
        user: item.user,
        commandLine: item.commandLine,
        threads: item.threads,
        startTime: item.startTime,
      }));
    }

    if (command.status === 'FAILED' || command.status === 'TIMEOUT') {
      throw new Error(
        command.errorMessage || 'Agent không trả được danh sách tiến trình.'
      );
    }
  }

  throw new Error('Hết thời gian chờ Agent trả danh sách tiến trình.');
}

function formatDate(
  value: string | number[] | null | undefined
): string {
  const date = toDate(value);

  if (!date) return '—';

  return date.toLocaleString('vi-VN', {
    day: '2-digit',
    month: '2-digit',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
}

function formatNumber(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return '—';

  return value.toFixed(1);
}

function processStatusLabel(status: string | null | undefined): string {
  if (!status) return 'Không rõ';

  const normalized = status.toUpperCase();

  const labels: Record<string, string> = {
    RUNNING: 'Đang chạy',
    SLEEPING: 'Đang chờ',
    WAITING: 'Đang chờ',
    BLOCKED: 'Bị chặn',
    STOPPED: 'Đã dừng',
    ZOMBIE: 'Zombie',
    IDLE: 'Nhàn rỗi',
  };

  return labels[normalized] || status;
}

function processStatusColor(
  status: string | null | undefined,
  isDark: boolean
): string {
  const normalized = status?.toUpperCase();

  if (normalized === 'RUNNING') {
    return isDark
      ? 'bg-emerald-500/10 text-emerald-400'
      : 'bg-emerald-50 text-emerald-700';
  }

  if (normalized === 'STOPPED' || normalized === 'ZOMBIE') {
    return isDark
      ? 'bg-rose-500/10 text-rose-400'
      : 'bg-rose-50 text-rose-700';
  }

  return isDark
    ? 'bg-slate-700/60 text-slate-300'
    : 'bg-slate-100 text-slate-600';
}

// ======================================================
// COMPONENT
// ======================================================

export default function RemoteCommandsPage() {
  const { isDark, toggleTheme } = useTheme();

  // --------------------------------------------------
  // DATA
  // --------------------------------------------------

  const [clients, setClients] = useState<ClientInfo[]>([]);
  const [commands, setCommands] = useState<RemoteCommandInfo[]>([]);

  const [processes, setProcesses] = useState<ProcessRow[]>([]);

  // Chống gọi chồng lệnh LIST_PROCESSES và bỏ kết quả của Client cũ.
  const processFetchingRef = useRef(false);
  const selectedClientIdRef = useRef('');

  // PID vừa kết thúc thành công: ẩn khỏi danh sách một lúc, phòng khi
  // một lần làm mới đang chạy dở trả về dữ liệu chụp trước lúc kill.
  const recentlyKilledRef = useRef<Map<number, number>>(new Map());
  const [processCollectedAt, setProcessCollectedAt] =
    useState<string | number[] | null>(null);

  // --------------------------------------------------
  // SELECTION
  // --------------------------------------------------

  const [selectedClientId, setSelectedClientId] = useState('');

  const [selectedCommand, setSelectedCommand] =
    useState<CommandAction | null>(null);

  // Danh sách PID được tích chọn (chọn được nhiều tiến trình).
  const [selectedPids, setSelectedPids] = useState<number[]>([]);

  // Nhóm tiến trình đang mở rộng + chế độ gom nhóm theo tên.
  const [groupByName, setGroupByName] = useState(true);
  const [expandedGroups, setExpandedGroups] = useState<string[]>([]);

  // Hộp thoại xác nhận / theo dõi kết thúc tiến trình.
  const [killPhase, setKillPhase] = useState<KillPhase>('closed');
  const [killItems, setKillItems] = useState<KillItem[]>([]);
  const processSectionRef = useRef<HTMLElement | null>(null);

  const [selectedDetail, setSelectedDetail] =
    useState<RemoteCommandInfo | null>(null);

  // --------------------------------------------------
  // FILTERS
  // --------------------------------------------------

  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState('ALL');
  const [typeFilter, setTypeFilter] = useState('ALL');

  const [processSearch, setProcessSearch] = useState('');
  const [processSort, setProcessSort] =
    useState<ProcessSortField>('cpuUsage');

  const [showAllProcesses, setShowAllProcesses] = useState(false);

  // --------------------------------------------------
  // LOADING
  // --------------------------------------------------

  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [sending, setSending] = useState(false);

  const [processLoading, setProcessLoading] = useState(false);
  const [processRefreshing, setProcessRefreshing] = useState(false);

  // --------------------------------------------------
  // MESSAGES
  // --------------------------------------------------

  const [error, setError] = useState('');
  const [success, setSuccess] = useState('');
  const [processError, setProcessError] = useState('');

  // --------------------------------------------------
  // THEME
  // --------------------------------------------------

  const theme = {
    page: isDark
      ? 'bg-[#070D19] text-slate-100'
      : 'bg-slate-50 text-slate-900',

    card: isDark
      ? 'bg-[#0D1627] border-slate-800'
      : 'bg-white border-slate-200',

    cardHover: isDark
      ? 'hover:bg-slate-800/60 hover:border-slate-700'
      : 'hover:bg-slate-50 hover:border-slate-300',

    input: isDark
      ? 'bg-[#080F1D] border-slate-700 text-slate-200 placeholder:text-slate-500'
      : 'bg-white border-slate-300 text-slate-800 placeholder:text-slate-400',

    muted: isDark ? 'text-slate-400' : 'text-slate-500',

    heading: isDark ? 'text-white' : 'text-slate-900',

    divider: isDark ? 'border-slate-800' : 'border-slate-200',

    tableHead: isDark
      ? 'bg-slate-950/70 text-slate-400'
      : 'bg-slate-50 text-slate-500',

    terminal: isDark
      ? 'bg-[#050A13] border-slate-800'
      : 'bg-slate-950 border-slate-800',

    selectedRow: isDark
      ? 'bg-cyan-500/10 border-l-2 border-l-cyan-500'
      : 'bg-cyan-50 border-l-2 border-l-cyan-500',
  };

  // --------------------------------------------------
  // DERIVED DATA
  // --------------------------------------------------

  const selectedClient = useMemo(
    () => clients.find(
      (client) => client.clientId === selectedClientId
    ),
    [clients, selectedClientId]
  );

  const selectedSet = useMemo(
    () => new Set(selectedPids),
    [selectedPids]
  );

  const onlineClients = useMemo(
    () => clients.filter(
      (client) => client.status === 'ONLINE'
    ),
    [clients]
  );

  const filteredProcesses = useMemo(() => {
    const keyword = processSearch.trim().toLowerCase();

    const result = processes.filter((process) => {
      const matchesSearch =
        !keyword ||
        process.name?.toLowerCase().includes(keyword) ||
        String(process.pid).includes(keyword) ||
        process.user?.toLowerCase().includes(keyword) ||
        process.commandLine?.toLowerCase().includes(keyword);

      return matchesSearch;
    });

    return [...result].sort((a, b) => {
      if (processSort === 'name') {
        return (a.name || '').localeCompare(b.name || '');
      }

      return (b[processSort] ?? 0) - (a[processSort] ?? 0);
    });
  }, [processes, processSearch, processSort]);

  // Gom các tiến trình cùng tên thành nhóm; nhóm xếp theo tổng CPU/RAM.
  const processGroups = useMemo<ProcessGroup[]>(() => {
    const map = new Map<string, ProcessGroup>();

    for (const process of filteredProcesses) {
      const name = process.name || 'Unknown process';
      const key = groupByName ? name : `pid-${process.pid}`;

      let group = map.get(key);

      if (!group) {
        group = {
          key,
          name,
          members: [],
          cpuUsage: 0,
          memoryUsage: 0,
        };
        map.set(key, group);
      }

      group.members.push(process);
      group.cpuUsage += process.cpuUsage ?? 0;
      group.memoryUsage += process.memoryUsage ?? 0;
    }

    return [...map.values()].sort((a, b) => {
      if (processSort === 'name') {
        return a.name.localeCompare(b.name);
      }

      return (b[processSort] ?? 0) - (a[processSort] ?? 0);
    });
  }, [filteredProcesses, groupByName, processSort]);

  const displayedGroups = useMemo(
    () => showAllProcesses
      ? processGroups
      : processGroups.slice(0, 100),
    [processGroups, showAllProcesses]
  );

  const allFilteredSelected =
    filteredProcesses.length > 0 &&
    filteredProcesses.every((process) => selectedSet.has(process.pid));

  const someFilteredSelected =
    !allFilteredSelected &&
    filteredProcesses.some((process) => selectedSet.has(process.pid));

  const filteredCommands = useMemo(() => {
    return commands.filter((command) => {
      const matchesSearch =
        !search ||
        command.clientId?.toLowerCase().includes(search.toLowerCase()) ||
        String(command.commandId).includes(search) ||
        command.requestedBy?.toLowerCase().includes(search.toLowerCase());

      const matchesStatus =
        statusFilter === 'ALL' ||
        command.status === statusFilter;

      const matchesType =
        typeFilter === 'ALL' ||
        command.commandType === typeFilter;

      return matchesSearch && matchesStatus && matchesType;
    });
  }, [commands, search, statusFilter, typeFilter]);

  const stats = useMemo(() => ({
    total: commands.length,

    pending: commands.filter(
      (item) =>
        item.status === 'PENDING' ||
        item.status === 'SENT'
    ).length,

    running: commands.filter(
      (item) => item.status === 'RUNNING'
    ).length,

    completed: commands.filter(
      (item) => item.status === 'COMPLETED'
    ).length,

    failed: commands.filter(
      (item) =>
        item.status === 'FAILED' ||
        item.status === 'TIMEOUT'
    ).length,
  }), [commands]);

  // --------------------------------------------------
  // LOAD CLIENTS
  // --------------------------------------------------

  const loadClients = useCallback(async () => {
    const data = await getClients();
    setClients(data);
  }, []);

  // --------------------------------------------------
  // LOAD COMMAND HISTORY
  // --------------------------------------------------

  const loadCommands = useCallback(async (showLoading = false) => {
    if (showLoading) setRefreshing(true);

    try {
      const data = await getRemoteCommands({
        page: 0,
        size: 50,
      });

      setCommands(data.content ?? []);
      setError('');
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : 'Không thể tải lịch sử lệnh.'
      );
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }, []);

  // --------------------------------------------------
  // LOAD PROCESS LIST
  // --------------------------------------------------

  const loadProcesses = useCallback(async (manual = false) => {
    if (!selectedClientId) {
      setProcesses([]);
      setSelectedPids([]);
      setProcessCollectedAt(null);
      return;
    }

    if (processFetchingRef.current) return;
    processFetchingRef.current = true;

    const requestedClientId = selectedClientId;

    if (manual) {
      setProcessRefreshing(true);
    } else {
      setProcessLoading(true);
    }

    try {
      let latestProcesses: ProcessRow[];
      let collectedAt: string | number[] | null;
      let notice = '';

      try {
        latestProcesses = await fetchLiveProcesses(requestedClientId);
        collectedAt = new Date().toISOString();
      } catch (liveError) {
        // Agent cũ chưa hỗ trợ LIST_PROCESSES hoặc lỗi tạm thời:
        // dùng ảnh chụp giám sát gần nhất (chỉ gồm các tiến trình nặng nhất).
        const metrics: LatestMetrics | null =
          await getLatestMetrics(requestedClientId);

        latestProcesses = metrics?.processes ?? [];
        collectedAt = metrics?.collectedAt ?? null;

        notice =
          'Không lấy được danh sách trực tiếp (' +
          (liveError instanceof Error ? liveError.message : 'lỗi không rõ') +
          '). Đang hiển thị ảnh chụp giám sát gần nhất, chỉ gồm các tiến trình dùng nhiều tài nguyên nhất.';
      }

      // Người dùng đã đổi sang máy khác trong lúc chờ: bỏ kết quả này.
      if (selectedClientIdRef.current !== requestedClientId) return;

      const now = Date.now();

      for (const [pid, at] of recentlyKilledRef.current) {
        if (now - at > 10000) recentlyKilledRef.current.delete(pid);
      }

      const visibleProcesses = latestProcesses.filter(
        (process) => !recentlyKilledRef.current.has(process.pid)
      );

      setProcesses(visibleProcesses);
      setProcessCollectedAt(collectedAt);
      setProcessError(notice);

      // Giữ lại các tiến trình đang được chọn nếu còn tồn tại; PID đã
      // biến mất khỏi danh sách mới thì bỏ chọn để không gửi nhầm lệnh.
      const alive = new Set(visibleProcesses.map((process) => process.pid));

      setSelectedPids((current) => {
        const next = current.filter((pid) => alive.has(pid));

        return next.length === current.length ? current : next;
      });
    } catch (err) {
      setProcesses([]);
      setSelectedPids([]);

      setProcessError(
        err instanceof Error
          ? err.message
          : 'Không thể tải danh sách tiến trình.'
      );
    } finally {
      processFetchingRef.current = false;
      setProcessLoading(false);
      setProcessRefreshing(false);
    }
  }, [selectedClientId]);

  // --------------------------------------------------
  // INITIAL LOAD + COMMAND POLLING
  // --------------------------------------------------

  const loadData = useCallback(async () => {
    try {
      await Promise.all([
        loadClients(),
        loadCommands(),
      ]);
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : 'Không thể tải dữ liệu Remote Commands.'
      );

      setLoading(false);
    }
  }, [loadClients, loadCommands]);

  useEffect(() => {
    void loadData();

    const timer = window.setInterval(() => {
      void loadCommands();
    }, 5000);

    return () => window.clearInterval(timer);
  }, [loadData, loadCommands]);

  // --------------------------------------------------
  // PROCESS POLLING
  // --------------------------------------------------

  useEffect(() => {
    selectedClientIdRef.current = selectedClientId;
  }, [selectedClientId]);

  useEffect(() => {
    if (!selectedClientId) {
      setProcesses([]);
      setSelectedPids([]);
      setProcessCollectedAt(null);
      setProcessError('');
      return;
    }

    // Tải ngay khi đổi Client.
    void loadProcesses();

    // Cập nhật danh sách tiến trình định kỳ.
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        void loadProcesses();
      }
    }, 10000);

    return () => window.clearInterval(timer);
  }, [selectedClientId, loadProcesses]);

  // --------------------------------------------------
  // COMMAND EXECUTION
  // --------------------------------------------------

  // Theo dõi lệnh vừa gửi mỗi 0,4 giây để hiện kết quả ngay,
  // không phải chờ chu kỳ làm mới 5 giây của danh sách.
  const watchCommand = async (
    commandId: number,
    killedPid: number | null
  ) => {
    const deadline = Date.now() + 30000;

    while (Date.now() < deadline) {
      await new Promise((resolve) => window.setTimeout(resolve, 400));

      try {
        const command = await getRemoteCommand(commandId);

        if (command.status === 'COMPLETED') {
          setError('');
          setSuccess(
            command.result || `Lệnh #${commandId} đã thực hiện thành công.`
          );

          // Gỡ tiến trình khỏi danh sách ngay, không chờ Agent gửi
          // lại ảnh chụp tiến trình mới.
          if (killedPid !== null) {
            recentlyKilledRef.current.set(killedPid, Date.now());

            setProcesses((current) =>
              current.filter((process) => process.pid !== killedPid)
            );
          }

          void loadCommands();
          return;
        }

        if (command.status === 'FAILED' || command.status === 'TIMEOUT') {
          setSuccess('');
          setError(
            command.errorMessage || `Lệnh #${commandId} thất bại.`
          );

          void loadCommands();
          return;
        }
      } catch {
        // Lỗi mạng thoáng qua: thử lại ở vòng sau.
      }
    }
  };

  const executeCommand = async () => {
    if (!selectedClientId || !selectedCommand) {
      setError('Vui lòng chọn máy Client và loại lệnh.');
      return;
    }

    if (!selectedClient || selectedClient.status !== 'ONLINE') {
      setError('Máy Client hiện không ONLINE. Không thể gửi lệnh.');
      return;
    }

    setSending(true);
    setError('');
    setSuccess('');

    try {
      const response = await createRemoteCommand(
        selectedClientId,
        selectedCommand.type
      );

      setSuccess(
        `Đã tạo lệnh #${response.commandId}. Đang chờ Agent xử lý.`
      );

      void watchCommand(response.commandId, null);

      setSelectedCommand(null);

      await loadCommands();
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : 'Không thể gửi lệnh đến máy Client.'
      );
    } finally {
      setSending(false);
    }
  };


  // --------------------------------------------------
  // KẾT THÚC NHIỀU TIẾN TRÌNH
  // --------------------------------------------------

  const updateKillItem = (pid: number, patch: Partial<KillItem>) => {
    setKillItems((items) =>
      items.map((item) =>
        item.pid === pid ? { ...item, ...patch } : item
      )
    );
  };

  const openKillDialog = (pids: number[]) => {
    const targets = processes.filter((process) => pids.includes(process.pid));

    if (targets.length === 0) {
      setError('Chưa chọn tiến trình nào (hoặc tiến trình đã không còn).');
      return;
    }

    if (targets.length > MAX_KILL_BATCH) {
      setError(
        `Mỗi lần chỉ kết thúc tối đa ${MAX_KILL_BATCH} tiến trình. ` +
        `Đã lấy ${MAX_KILL_BATCH} tiến trình đầu tiên.`
      );
    } else {
      setError('');
    }

    setSuccess('');

    setKillItems(
      targets.slice(0, MAX_KILL_BATCH).map((process) => ({
        pid: process.pid,
        name: process.name || 'Unknown process',
        status: 'sending',
        message: '',
      }))
    );

    setKillPhase('confirm');
  };

  const closeKillDialog = () => {
    if (killPhase === 'running') return;

    setKillPhase('closed');
    setKillItems([]);
  };

  // Chờ Agent báo kết quả của một lệnh KILL_PROCESS (kiểm tra mỗi 0,4 giây).
  const watchKillCommand = async (
    commandId: number,
    pid: number
  ): Promise<boolean> => {
    const deadline = Date.now() + 30000;

    while (Date.now() < deadline) {
      await sleep(400);

      try {
        const command = await getRemoteCommand(commandId);

        if (command.status === 'COMPLETED') {
          updateKillItem(pid, {
            status: 'ok',
            message: command.result || 'Agent đã kết thúc tiến trình.',
          });
          return true;
        }

        if (command.status === 'FAILED' || command.status === 'TIMEOUT') {
          updateKillItem(pid, {
            status: 'fail',
            message:
              command.errorMessage ||
              (command.status === 'TIMEOUT'
                ? 'Agent không phản hồi kịp (quá thời gian).'
                : 'Agent không kết thúc được tiến trình.'),
          });
          return false;
        }
      } catch {
        // Lỗi mạng thoáng qua: thử lại ở vòng sau.
      }
    }

    updateKillItem(pid, {
      status: 'fail',
      message: 'Hết thời gian chờ Agent phản hồi.',
    });

    return false;
  };

  const executeKill = async () => {
    if (!selectedClientId || !selectedClient || selectedClient.status !== 'ONLINE') {
      setError('Máy Client hiện không ONLINE. Không thể gửi lệnh.');
      return;
    }

    const items = killItems;

    if (items.length === 0) return;

    const clientId = selectedClientId;

    setKillPhase('running');
    setError('');
    setSuccess('');

    // Gửi đồng thời mọi lệnh; Agent xử lý song song từng PID.
    const outcomes = await Promise.all(
      items.map(async (item) => {
        try {
          const created = await createRemoteCommand(
            clientId,
            'KILL_PROCESS',
            { pid: item.pid }
          );

          updateKillItem(item.pid, {
            status: 'waiting',
            message: `Đã tạo lệnh #${created.commandId}, đang chờ Agent...`,
          });

          const ok = await watchKillCommand(created.commandId, item.pid);

          return { pid: item.pid, ok };
        } catch (err) {
          updateKillItem(item.pid, {
            status: 'fail',
            message:
              err instanceof Error
                ? err.message
                : 'Không thể gửi lệnh đến Agent.',
          });

          return { pid: item.pid, ok: false };
        }
      })
    );

    const okPids = outcomes.filter((o) => o.ok).map((o) => o.pid);

    // Xác minh thật sự: lấy lại danh sách tiến trình trực tiếp rồi kiểm tra
    // PID đã biến mất chưa (Agent báo xong nhưng tiến trình có thể tự khởi
    // động lại hoặc bị kẹt).
    if (okPids.length > 0) {
      await sleep(800);

      try {
        const live = await fetchLiveProcesses(clientId);

        if (selectedClientIdRef.current === clientId) {
          const alive = new Set(live.map((process) => process.pid));

          for (const pid of okPids) {
            if (alive.has(pid)) {
              updateKillItem(pid, {
                status: 'fail',
                message:
                  'Agent báo đã dừng nhưng tiến trình vẫn còn trong danh sách ' +
                  '(có thể được tự khởi động lại).',
              });
            }
          }

          setProcesses(live);
          setProcessCollectedAt(new Date().toISOString());
          setProcessError('');
          setSelectedPids((current) =>
            current.filter((pid) => alive.has(pid))
          );
        }
      } catch {
        // Không xác minh được: tạm gỡ các PID đã thành công khỏi danh sách.
        const done = new Set(okPids);

        setProcesses((current) =>
          current.filter((process) => !done.has(process.pid))
        );
        setSelectedPids((current) =>
          current.filter((pid) => !done.has(pid))
        );
      }
    }

    setKillPhase('done');
    void loadCommands();
  };

  const retryFailedKills = () => {
    const failed = killItems.filter((item) => item.status === 'fail');

    openKillDialog(failed.map((item) => item.pid));
  };

  // --------------------------------------------------
  // CHỌN TIẾN TRÌNH
  // --------------------------------------------------

  const togglePid = (pid: number) => {
    setSelectedPids((current) =>
      current.includes(pid)
        ? current.filter((value) => value !== pid)
        : [...current, pid]
    );
  };

  const setPidsSelected = (pids: number[], selected: boolean) => {
    setSelectedPids((current) => {
      const next = new Set(current);

      for (const pid of pids) {
        if (selected) next.add(pid);
        else next.delete(pid);
      }

      return [...next];
    });
  };

  const toggleGroupExpanded = (key: string) => {
    setExpandedGroups((current) =>
      current.includes(key)
        ? current.filter((value) => value !== key)
        : [...current, key]
    );
  };

  // Cảnh báo trước khi kết thúc các tiến trình nhạy cảm.
  const killWarnings = useMemo(() => {
    const warnings: string[] = [];

    const targets = killItems
      .map((item) => processes.find((process) => process.pid === item.pid))
      .filter((process): process is ProcessRow => Boolean(process));

    const browserMain = targets.filter((process) =>
      describeProcess(process).includes('đóng = tắt cả trình duyệt')
    );

    if (browserMain.length > 0) {
      warnings.push(
        `Có ${browserMain.length} tiến trình chính của trình duyệt: kết thúc ` +
        'sẽ đóng toàn bộ cửa sổ và tab của trình duyệt đó.'
      );
    }

    const rootOwned = targets.filter((process) => process.user === 'root');

    if (rootOwned.length > 0) {
      warnings.push(
        `Có ${rootOwned.length} tiến trình của root/hệ thống: có thể cần ` +
        'quyền sudo trên Client và làm hệ thống mất ổn định.'
      );
    }

    return warnings;
  }, [killItems, processes]);

  const renderProcessRow = (process: ProcessRow, nested: boolean) => {
    const isSelected = selectedSet.has(process.pid);

    return (
      <tr
        key={process.pid}
        onClick={() => togglePid(process.pid)}
        className={`border-t ${theme.divider} cursor-pointer transition-colors ${
          isSelected ? theme.selectedRow : theme.cardHover
        }`}
      >
        <td className="px-5 py-3">
          <input
            type="checkbox"
            checked={isSelected}
            onChange={() => togglePid(process.pid)}
            onClick={(e) => e.stopPropagation()}
            className="w-4 h-4 accent-cyan-500 cursor-pointer"
            aria-label={`Chọn tiến trình ${process.name} (PID ${process.pid})`}
          />
        </td>

        <td className={`py-3 pr-5 ${nested ? 'pl-12' : 'pl-5'}`}>
          <div className="flex items-center gap-2">
            <div
              className={`p-2 rounded-lg ${
                isSelected
                  ? 'bg-cyan-500/10 text-cyan-500'
                  : isDark
                    ? 'bg-slate-800 text-slate-400'
                    : 'bg-slate-100 text-slate-500'
              }`}
            >
              <Terminal size={15} />
            </div>

            <div className="min-w-0">
              <p className={`text-sm font-semibold truncate max-w-[280px] ${theme.heading}`}>
                {process.name || 'Unknown process'}
              </p>

              {describeProcess(process) && (
                <p className="text-[10px] mt-0.5 font-semibold text-cyan-500">
                  {describeProcess(process)}
                </p>
              )}

              <p
                className={`text-[10px] mt-0.5 truncate max-w-[280px] ${theme.muted}`}
                title={process.commandLine || undefined}
              >
                {process.user ? `${process.user} · ` : ''}
                {process.commandLine || '—'}
              </p>
            </div>
          </div>
        </td>

        <td className="px-5 py-3">
          <span className="font-mono text-xs font-bold text-cyan-500">
            {process.pid}
          </span>
        </td>

        <td className="px-5 py-3">
          <div className="flex items-center gap-2">
            <Cpu size={14} className={theme.muted} />
            <span className={`text-xs font-semibold ${theme.heading}`}>
              {formatNumber(process.cpuUsage)}%
            </span>
          </div>
        </td>

        <td className="px-5 py-3">
          <div className="flex items-center gap-2">
            <MemoryStick size={14} className={theme.muted} />
            <span className={`text-xs font-semibold ${theme.heading}`}>
              {formatBytes(process.memoryUsage)}
            </span>
          </div>
        </td>

        <td className="px-5 py-3">
          <span
            className={`inline-flex px-2.5 py-1 rounded-full text-[10px] font-bold ${processStatusColor(process.status, isDark)}`}
          >
            {processStatusLabel(process.status)}
          </span>
        </td>

        <td className="px-5 py-3 text-right">
          <button
            onClick={(e) => {
              e.stopPropagation();
              openKillDialog([process.pid]);
            }}
            className="inline-flex items-center gap-1.5 px-3 py-2 rounded-lg text-xs font-semibold text-rose-500 hover:bg-rose-500/10 transition-colors"
          >
            <Trash2 size={13} />
            Kết thúc
          </button>
        </td>
      </tr>
    );
  };

  const renderGroupRow = (group: ProcessGroup, expanded: boolean) => {
    const pids = group.members.map((member) => member.pid);
    const selectedCount = pids.filter((pid) => selectedSet.has(pid)).length;
    const allSelected = selectedCount === pids.length;
    const someSelected = selectedCount > 0 && !allSelected;

    return (
      <tr
        key={`group-${group.key}`}
        onClick={() => toggleGroupExpanded(group.key)}
        className={`border-t ${theme.divider} cursor-pointer transition-colors ${
          allSelected ? theme.selectedRow : theme.cardHover
        }`}
      >
        <td className="px-5 py-3">
          <input
            type="checkbox"
            checked={allSelected}
            ref={(el) => {
              if (el) el.indeterminate = someSelected;
            }}
            onChange={() => setPidsSelected(pids, !allSelected)}
            onClick={(e) => e.stopPropagation()}
            className="w-4 h-4 accent-cyan-500 cursor-pointer"
            aria-label={`Chọn cả nhóm ${group.name}`}
          />
        </td>

        <td className="px-5 py-3">
          <div className="flex items-center gap-2">
            <div
              className={`p-2 rounded-lg ${
                isDark ? 'bg-slate-800 text-cyan-400' : 'bg-slate-100 text-cyan-600'
              }`}
            >
              <Layers size={15} />
            </div>

            <div className="min-w-0">
              <p className={`text-sm font-semibold truncate max-w-[280px] ${theme.heading}`}>
                {group.name}
              </p>

              <p className="text-[10px] mt-0.5 font-semibold text-cyan-500">
                {group.members.length} tiến trình
                {selectedCount > 0 ? ` · đã chọn ${selectedCount}` : ''}
              </p>
            </div>

            {expanded
              ? <ChevronDown size={16} className={theme.muted} />
              : <ChevronRight size={16} className={theme.muted} />
            }
          </div>
        </td>

        <td className={`px-5 py-3 text-xs ${theme.muted}`}>—</td>

        <td className="px-5 py-3">
          <div className="flex items-center gap-2">
            <Cpu size={14} className={theme.muted} />
            <span className={`text-xs font-semibold ${theme.heading}`}>
              {formatNumber(group.cpuUsage)}%
            </span>
          </div>
        </td>

        <td className="px-5 py-3">
          <div className="flex items-center gap-2">
            <MemoryStick size={14} className={theme.muted} />
            <span className={`text-xs font-semibold ${theme.heading}`}>
              {formatBytes(group.memoryUsage)}
            </span>
          </div>
        </td>

        <td className={`px-5 py-3 text-xs ${theme.muted}`}>Tổng nhóm</td>

        <td className="px-5 py-3 text-right">
          <button
            onClick={(e) => {
              e.stopPropagation();
              openKillDialog(pids);
            }}
            className="inline-flex items-center gap-1.5 px-3 py-2 rounded-lg text-xs font-semibold text-rose-500 hover:bg-rose-500/10 transition-colors"
          >
            <Trash2 size={13} />
            Kết thúc cả nhóm
          </button>
        </td>
      </tr>
    );
  };

  // --------------------------------------------------
  // STATISTICS CARDS
  // --------------------------------------------------

  const statCards = [
    {
      title: 'Tổng lệnh',
      value: stats.total,
      icon: Command,
      color: 'text-cyan-500',
      bg: 'bg-cyan-500/10',
    },
    {
      title: 'Đang chờ',
      value: stats.pending,
      icon: Clock3,
      color: 'text-amber-500',
      bg: 'bg-amber-500/10',
    },
    {
      title: 'Đang thực thi',
      value: stats.running,
      icon: Activity,
      color: 'text-violet-500',
      bg: 'bg-violet-500/10',
    },
    {
      title: 'Thành công',
      value: stats.completed,
      icon: CheckCircle2,
      color: 'text-emerald-500',
      bg: 'bg-emerald-500/10',
    },
    {
      title: 'Thất bại',
      value: stats.failed,
      icon: XCircle,
      color: 'text-rose-500',
      bg: 'bg-rose-500/10',
    },
  ];

  // ======================================================
  // RENDER
  // ======================================================

  return (
    <div
      className={`min-h-screen p-4 md:p-6 xl:p-8 transition-colors duration-200 ${theme.page}`}
    >
      {/* =================================================
          HEADER
      ================================================= */}

      <div className="flex flex-col xl:flex-row xl:items-center justify-between gap-5 mb-7">
        <div>
          <div className="flex items-center gap-2 mb-2">
            <div className="p-2 rounded-xl bg-cyan-500/10 text-cyan-500">
              <Terminal size={22} />
            </div>

            <span className="text-xs font-bold tracking-[0.2em] text-cyan-500 uppercase">
              System Administration
            </span>
          </div>

          <h1 className={`text-2xl md:text-3xl font-bold ${theme.heading}`}>
            Remote Commands
          </h1>

          <p className={`mt-2 text-sm ${theme.muted}`}>
            Quản trị máy Client, theo dõi tiến trình và thực hiện lệnh từ xa.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-3">
          <div
            className={`flex items-center gap-2 px-4 py-2.5 rounded-xl border ${theme.card}`}
          >
            <span className="relative flex h-2.5 w-2.5">
              <span className="absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-60 animate-ping" />
              <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-emerald-500" />
            </span>

            <span className="text-sm font-medium">
              {onlineClients.length} máy trực tuyến
            </span>
          </div>

          <button
            onClick={() => toggleTheme(isDark ? 'light' : 'dark')}
            className={`p-2.5 rounded-xl border transition-colors ${theme.card} ${theme.cardHover}`}
            title={isDark ? 'Chuyển sang giao diện sáng' : 'Chuyển sang giao diện tối'}
          >
            {isDark
              ? <Sun size={19} className="text-amber-400" />
              : <Moon size={19} className="text-slate-600" />
            }
          </button>

          <button
            onClick={() => void loadCommands(true)}
            disabled={refreshing}
            className="flex items-center gap-2 px-4 py-2.5 rounded-xl bg-cyan-600 hover:bg-cyan-500 text-white text-sm font-semibold transition-colors disabled:opacity-50"
          >
            <RefreshCw
              size={16}
              className={refreshing ? 'animate-spin' : ''}
            />
            Làm mới
          </button>
        </div>
      </div>

      {/* =================================================
          GLOBAL NOTIFICATIONS
      ================================================= */}

      {error && (
        <div className="flex items-start gap-3 p-4 mb-5 rounded-xl border border-rose-500/30 bg-rose-500/10 text-rose-500">
          <AlertCircle size={19} className="mt-0.5 shrink-0" />

          <div className="flex-1 text-sm">{error}</div>

          <button onClick={() => setError('')}>
            <X size={17} />
          </button>
        </div>
      )}

      {success && (
        <div className="flex items-start gap-3 p-4 mb-5 rounded-xl border border-emerald-500/30 bg-emerald-500/10 text-emerald-500">
          <CheckCircle2 size={19} className="mt-0.5 shrink-0" />

          <div className="flex-1 text-sm">{success}</div>

          <button onClick={() => setSuccess('')}>
            <X size={17} />
          </button>
        </div>
      )}

      {/* =================================================
          STATISTICS
      ================================================= */}

      <div className="grid grid-cols-2 md:grid-cols-3 xl:grid-cols-5 gap-4 mb-7">
        {statCards.map((item) => {
          const Icon = item.icon;

          return (
            <div
              key={item.title}
              className={`rounded-2xl border p-4 md:p-5 transition-colors ${theme.card}`}
            >
              <div className="flex items-center justify-between gap-2">
                <span className={`text-xs md:text-sm ${theme.muted}`}>
                  {item.title}
                </span>

                <div className={`p-2 rounded-xl ${item.bg} ${item.color}`}>
                  <Icon size={18} />
                </div>
              </div>

              <div className={`text-2xl md:text-3xl font-bold mt-3 ${theme.heading}`}>
                {loading ? '—' : item.value}
              </div>
            </div>
          );
        })}
      </div>

      {/* =================================================
          CLIENT SELECTION + COMMAND ACTIONS
      ================================================= */}

      <div className="grid grid-cols-1 xl:grid-cols-3 gap-6 mb-7">
        {/* CLIENT SELECTION */}

        <section className={`xl:col-span-1 rounded-2xl border p-5 ${theme.card}`}>
          <div className="flex items-center gap-2 mb-5">
            <div className="p-2 rounded-lg bg-cyan-500/10 text-cyan-500">
              <Server size={19} />
            </div>

            <div>
              <h2 className={`font-bold ${theme.heading}`}>
                Máy Client mục tiêu
              </h2>

              <p className={`text-xs mt-0.5 ${theme.muted}`}>
                Chọn máy cần quản trị
              </p>
            </div>
          </div>

          <label className={`block text-xs font-semibold mb-2 ${theme.muted}`}>
            DANH SÁCH MÁY TÍNH
          </label>

          <select
            value={selectedClientId}
            onChange={(e) => {
              setSelectedClientId(e.target.value);
              setSelectedPids([]);
              setSelectedCommand(null);
              setProcessSearch('');
              setProcessError('');
              setError('');
              setSuccess('');
            }}
            className={`w-full rounded-xl border px-3 py-3 text-sm outline-none focus:border-cyan-500 ${theme.input}`}
          >
            <option value="">-- Chọn máy Client --</option>

            {clients.map((client) => (
              <option key={client.clientId} value={client.clientId}>
                {client.hostname} - {client.status}
              </option>
            ))}
          </select>

          {selectedClient ? (
            <div
              className={`mt-4 p-4 rounded-xl border ${theme.divider} ${isDark ? 'bg-slate-950/60' : 'bg-slate-50'}`}
            >
              <div className="flex items-center justify-between gap-2 mb-3">
                <div className="flex items-center gap-2 min-w-0">
                  <Monitor size={18} className="text-cyan-500 shrink-0" />

                  <span className={`font-semibold text-sm truncate ${theme.heading}`}>
                    {selectedClient.hostname}
                  </span>
                </div>

                <span
                  className={`text-[10px] font-bold px-2 py-1 rounded-full ${
                    selectedClient.status === 'ONLINE'
                      ? 'bg-emerald-500/10 text-emerald-500'
                      : 'bg-rose-500/10 text-rose-500'
                  }`}
                >
                  {selectedClient.status}
                </span>
              </div>

              <div className={`space-y-2 text-xs ${theme.muted}`}>
                <div className="flex justify-between gap-3">
                  <span>Client ID</span>

                  <span className="font-mono text-right break-all">
                    {selectedClient.clientId}
                  </span>
                </div>

                <div className="flex justify-between gap-3">
                  <span>Địa chỉ IP</span>

                  <span className={theme.heading}>
                    {selectedClient.ipAddress || '—'}
                  </span>
                </div>

                <div className="flex justify-between gap-3">
                  <span>Hệ điều hành</span>

                  <span className={`${theme.heading} text-right`}>
                    {[selectedClient.osName, selectedClient.osVersion]
                      .filter(Boolean)
                      .join(' ') || '—'}
                  </span>
                </div>
              </div>
            </div>
          ) : (
            <div className={`mt-4 p-6 rounded-xl border border-dashed text-center ${theme.divider}`}>
              <Monitor size={28} className={`mx-auto mb-2 ${theme.muted}`} />

              <p className={`text-xs ${theme.muted}`}>
                Chưa chọn máy tính mục tiêu
              </p>
            </div>
          )}

          <div className={`mt-4 flex items-start gap-2 text-xs ${theme.muted}`}>
            <Shield size={15} className="text-cyan-500 shrink-0 mt-0.5" />

            <span>
              Chỉ gửi lệnh khi Client đang ONLINE. Backend vẫn kiểm tra
              quyền và trạng thái Agent trước khi thực thi.
            </span>
          </div>
        </section>

        {/* COMMAND ACTIONS */}

        <section className={`xl:col-span-2 rounded-2xl border p-5 ${theme.card}`}>
          <div className="flex items-center gap-2 mb-5">
            <div className="p-2 rounded-lg bg-violet-500/10 text-violet-500">
              <Command size={19} />
            </div>

            <div>
              <h2 className={`font-bold ${theme.heading}`}>
                Thao tác quản trị
              </h2>

              <p className={`text-xs mt-0.5 ${theme.muted}`}>
                Chọn thao tác cần thực hiện trên máy Client
              </p>
            </div>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
            {COMMAND_ACTIONS.map((action) => {
              const Icon = action.icon;
              const active = selectedCommand?.type === action.type;

              return (
                <button
                  key={action.type}
                  onClick={() => {
                    if (action.type === 'KILL_PROCESS') {
                      setSelectedCommand(null);
                      processSectionRef.current?.scrollIntoView({
                        behavior: 'smooth',
                        block: 'start',
                      });
                      return;
                    }

                    setSelectedCommand(
                      active ? null : action
                    );

                    setError('');
                    setSuccess('');
                  }}
                  className={`text-left p-4 rounded-xl border transition-all ${
                    active
                      ? 'border-cyan-500 bg-cyan-500/10 ring-1 ring-cyan-500/30'
                      : `${theme.divider} ${theme.cardHover}`
                  }`}
                >
                  <div className="flex items-center justify-between mb-4">
                    <div
                      className={`p-2.5 rounded-xl ${
                        action.type === 'RESTART'
                          ? 'bg-amber-500/10 text-amber-500'
                          : action.type === 'SHUTDOWN'
                            ? 'bg-rose-500/10 text-rose-500'
                            : 'bg-violet-500/10 text-violet-500'
                      }`}
                    >
                      <Icon size={21} />
                    </div>

                    {active && (
                      <CheckCircle2
                        size={18}
                        className="text-cyan-500"
                      />
                    )}
                  </div>

                  <h3 className={`text-sm font-bold ${theme.heading}`}>
                    {action.title}
                  </h3>

                  <p className={`text-xs leading-relaxed mt-2 ${theme.muted}`}>
                    {action.description}
                  </p>

                  <div className="mt-4 text-[10px] font-bold tracking-wider text-rose-500">
                    {action.type === 'KILL_PROCESS'
                      ? 'CHỌN Ở BẢNG TIẾN TRÌNH'
                      : 'CẦN XÁC NHẬN'}
                  </div>
                </button>
              );
            })}
          </div>

          {/* COMMAND CONFIRMATION */}

          {selectedCommand && (
            <div
              className={`mt-5 p-4 rounded-xl border ${
                isDark
                  ? 'border-amber-500/20 bg-amber-500/5'
                  : 'border-amber-200 bg-amber-50'
              }`}
            >
              <div className="flex flex-col md:flex-row md:items-center justify-between gap-4">
                <div className="flex items-start gap-3">
                  <AlertTriangle
                    size={19}
                    className="text-amber-500 shrink-0 mt-0.5"
                  />

                  <div>
                    <p className={`text-sm font-bold ${theme.heading}`}>
                      Xác nhận gửi: {selectedCommand.title}
                    </p>

                    <p className={`text-xs mt-1 ${theme.muted}`}>
                      {`${selectedClient?.hostname || 'Chưa chọn Client'}. Agent sẽ nhận và thực thi lệnh nếu đủ điều kiện.`}
                    </p>
                  </div>
                </div>

                <div className="flex items-center gap-2 shrink-0">
                  <button
                    onClick={() => {
                      setSelectedCommand(null);
                    }}
                    disabled={sending}
                    className={`px-4 py-2.5 rounded-lg border text-sm font-medium ${theme.divider} ${theme.cardHover}`}
                  >
                    Hủy
                  </button>

                  <button
                    onClick={() => void executeCommand()}
                    disabled={
                      sending ||
                      !selectedClientId ||
                      selectedClient?.status !== 'ONLINE'
                    }
                    className="flex items-center gap-2 px-4 py-2.5 rounded-lg bg-rose-600 hover:bg-rose-500 text-white text-sm font-semibold disabled:opacity-40 disabled:cursor-not-allowed"
                  >
                    {sending
                      ? <Loader2 size={16} className="animate-spin" />
                      : <ShieldAlert size={16} />
                    }

                    {sending ? 'Đang gửi...' : 'Xác nhận gửi lệnh'}
                  </button>
                </div>
              </div>
            </div>
          )}
        </section>
      </div>

      {/* =================================================
          RUNNING PROCESS LIST
      ================================================= */}

      <section
        ref={processSectionRef}
        className={`rounded-2xl border overflow-hidden mb-7 scroll-mt-4 ${theme.card}`}
      >
        {/* PROCESS HEADER */}

        <div className={`p-5 border-b ${theme.divider}`}>
          <div className="flex flex-col xl:flex-row xl:items-center justify-between gap-4">
            <div className="flex items-center gap-3">
              <div className="p-2 rounded-lg bg-violet-500/10 text-violet-500">
                <Activity size={20} />
              </div>

              <div>
                <h2 className={`font-bold ${theme.heading}`}>
                  Tiến trình đang hoạt động
                </h2>

                <p className={`text-xs mt-1 ${theme.muted}`}>
                  Danh sách tiến trình do Agent thu thập từ máy Client.
                </p>
              </div>
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <div
                className={`flex items-center gap-2 px-3 py-2 rounded-lg border text-xs ${theme.divider}`}
              >
                <Activity size={14} className="text-emerald-500" />

                <span className={theme.muted}>
                  {processes.length} tiến trình
                  {selectedPids.length > 0
                    ? ` · đã chọn ${selectedPids.length}`
                    : ''}
                </span>
              </div>

              <button
                onClick={() => void loadProcesses(true)}
                disabled={!selectedClientId || processRefreshing || processLoading}
                className="flex items-center gap-2 px-3 py-2 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-white text-xs font-semibold disabled:opacity-40"
              >
                <RefreshCw
                  size={14}
                  className={
                    processRefreshing || processLoading
                      ? 'animate-spin'
                      : ''
                  }
                />
                Làm mới tiến trình
              </button>
            </div>
          </div>
        </div>

        {/* PROCESS TOOLBAR */}

        <div className={`p-4 border-b ${theme.divider}`}>
          <div className="flex flex-col md:flex-row gap-3 md:items-center md:justify-between">
            <div className="relative flex-1 max-w-xl">
              <Search
                size={16}
                className={`absolute left-3 top-1/2 -translate-y-1/2 ${theme.muted}`}
              />

              <input
                value={processSearch}
                onChange={(e) => setProcessSearch(e.target.value)}
                disabled={!selectedClientId}
                placeholder="Tìm theo tên tiến trình hoặc PID..."
                className={`w-full pl-9 pr-3 py-2.5 rounded-lg border text-xs outline-none focus:border-cyan-500 disabled:opacity-50 ${theme.input}`}
              />
            </div>

            <div className="flex flex-wrap items-center gap-2">
              <button
                onClick={() => setGroupByName((current) => !current)}
                disabled={!selectedClientId}
                className={`flex items-center gap-1.5 px-3 py-2.5 rounded-lg border text-xs font-semibold disabled:opacity-50 ${
                  groupByName
                    ? 'border-cyan-500 bg-cyan-500/10 text-cyan-500'
                    : `${theme.divider} ${theme.muted}`
                }`}
              >
                <Layers size={14} />
                Gom theo tên
              </button>

              <ListFilter size={15} className={theme.muted} />

              <span className={`text-xs ${theme.muted}`}>
                Sắp xếp:
              </span>

              <select
                value={processSort}
                onChange={(e) =>
                  setProcessSort(e.target.value as ProcessSortField)
                }
                disabled={!selectedClientId}
                className={`px-3 py-2.5 rounded-lg border text-xs outline-none ${theme.input}`}
              >
                <option value="cpuUsage">CPU cao nhất</option>
                <option value="memoryUsage">Bộ nhớ cao nhất</option>
                <option value="name">Tên tiến trình</option>
              </select>
            </div>
          </div>
        </div>

        {/* PROCESS ERROR */}

        {processError && (
          <div className="p-4 border-b border-rose-500/20 bg-rose-500/5 text-rose-500 flex items-start gap-2">
            <AlertCircle size={17} className="shrink-0 mt-0.5" />

            <div className="flex-1 text-xs">
              {processError}
            </div>

            <button onClick={() => setProcessError('')}>
              <X size={15} />
            </button>
          </div>
        )}

        {/* PROCESS TABLE */}

        <div className="overflow-x-auto">
          <table className="w-full min-w-[850px] text-left">
            <thead className={theme.tableHead}>
              <tr className="text-[11px] uppercase tracking-wider">
                <th className="px-5 py-4 font-semibold w-12">
                  <input
                    type="checkbox"
                    checked={allFilteredSelected}
                    ref={(el) => {
                      if (el) el.indeterminate = someFilteredSelected;
                    }}
                    onChange={() =>
                      setPidsSelected(
                        filteredProcesses.map((process) => process.pid),
                        !allFilteredSelected
                      )
                    }
                    disabled={filteredProcesses.length === 0}
                    className="w-4 h-4 accent-cyan-500 cursor-pointer"
                    aria-label="Chọn tất cả tiến trình đang hiển thị"
                  />
                </th>

                <th className="px-5 py-4 font-semibold">
                  Tiến trình
                </th>

                <th className="px-5 py-4 font-semibold">
                  PID
                </th>

                <th className="px-5 py-4 font-semibold">
                  CPU
                </th>

                <th className="px-5 py-4 font-semibold">
                  Bộ nhớ
                </th>

                <th className="px-5 py-4 font-semibold">
                  Trạng thái
                </th>

                <th className="px-5 py-4 font-semibold text-right">
                  Thao tác
                </th>
              </tr>
            </thead>

            <tbody>
              {!selectedClientId ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-14 text-center ${theme.muted}`}
                  >
                    <Monitor size={30} className="mx-auto mb-3 opacity-40" />

                    <p className="text-sm font-medium">
                      Chưa chọn máy Client
                    </p>

                    <p className="text-xs mt-1">
                      Chọn một máy tính ở phía trên để xem tiến trình.
                    </p>
                  </td>
                </tr>
              ) : selectedClient?.status !== 'ONLINE' ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-14 text-center ${theme.muted}`}
                  >
                    <AlertTriangle
                      size={30}
                      className="mx-auto mb-3 text-amber-500"
                    />

                    <p className="text-sm font-medium">
                      Client hiện không trực tuyến
                    </p>

                    <p className="text-xs mt-1">
                      Không thể lấy danh sách tiến trình từ Agent.
                    </p>
                  </td>
                </tr>
              ) : processLoading && processes.length === 0 ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-14 text-center ${theme.muted}`}
                  >
                    <Loader2
                      size={25}
                      className="animate-spin mx-auto mb-3 text-cyan-500"
                    />

                    <span className="text-sm">
                      Đang tải danh sách tiến trình...
                    </span>
                  </td>
                </tr>
              ) : processes.length === 0 ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-14 text-center ${theme.muted}`}
                  >
                    <Activity size={30} className="mx-auto mb-3 opacity-40" />

                    <p className="text-sm font-medium">
                      Chưa có dữ liệu tiến trình
                    </p>

                    <p className="text-xs mt-1">
                      Agent chưa gửi danh sách Process trong dữ liệu giám sát mới nhất.
                    </p>

                    <button
                      onClick={() => void loadProcesses(true)}
                      className="mt-4 px-4 py-2 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-white text-xs font-semibold"
                    >
                      Thử tải lại
                    </button>
                  </td>
                </tr>
              ) : displayedGroups.length === 0 ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-12 text-center ${theme.muted}`}
                  >
                    <Search size={27} className="mx-auto mb-3 opacity-40" />

                    <p className="text-sm font-medium">
                      Không tìm thấy tiến trình
                    </p>

                    <p className="text-xs mt-1">
                      Thử tìm kiếm bằng tên khác hoặc PID.
                    </p>
                  </td>
                </tr>
              ) : (
                displayedGroups.map((group) => {
                  if (group.members.length === 1) {
                    return renderProcessRow(group.members[0], false);
                  }

                  const expanded = expandedGroups.includes(group.key);

                  return (
                    <React.Fragment key={group.key}>
                      {renderGroupRow(group, expanded)}

                      {expanded &&
                        group.members.map((member) =>
                          renderProcessRow(member, true)
                        )}
                    </React.Fragment>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        {/* PROCESS FOOTER */}

        <div className={`px-5 py-3 border-t ${theme.divider} flex flex-col md:flex-row md:items-center justify-between gap-2`}>
          <div className={`text-xs ${theme.muted}`}>
            {filteredProcesses.length} tiến trình phù hợp
            {groupByName ? ` · ${displayedGroups.length} / ${processGroups.length} nhóm` : ''}
          </div>

          <div className={`flex flex-wrap items-center gap-3 text-xs ${theme.muted}`}>
            {processGroups.length > 100 && (
              <button
                onClick={() => setShowAllProcesses((current) => !current)}
                className="text-cyan-500 hover:text-cyan-400 font-semibold"
              >
                {showAllProcesses
                  ? 'Thu gọn danh sách'
                  : 'Hiển thị tất cả'
                }
              </button>
            )}

            <span>
              Dữ liệu thu thập: {formatDate(processCollectedAt)}
            </span>

            <span>
              Tự cập nhật mỗi 10 giây
            </span>
          </div>
        </div>
      </section>

      {/* =================================================
          COMMAND HISTORY
      ================================================= */}

      <section className={`rounded-2xl border overflow-hidden ${theme.card}`}>
        <div className={`p-5 border-b ${theme.divider}`}>
          <div className="flex flex-col xl:flex-row xl:items-center justify-between gap-4">
            <div className="flex items-center gap-3">
              <div className="p-2 rounded-lg bg-cyan-500/10 text-cyan-500">
                <History size={20} />
              </div>

              <div>
                <h2 className={`font-bold ${theme.heading}`}>
                  Lịch sử thực thi lệnh
                </h2>

                <p className={`text-xs mt-1 ${theme.muted}`}>
                  Dữ liệu được lấy trực tiếp từ Backend PBL4.
                </p>
              </div>
            </div>

            <div className="flex flex-col sm:flex-row gap-2">
              <div className="relative">
                <Search
                  size={16}
                  className={`absolute left-3 top-1/2 -translate-y-1/2 ${theme.muted}`}
                />

                <input
                  value={search}
                  onChange={(e) => setSearch(e.target.value)}
                  placeholder="Tìm ID, Client, người gửi..."
                  className={`w-full sm:w-60 pl-9 pr-3 py-2.5 rounded-lg border text-xs outline-none focus:border-cyan-500 ${theme.input}`}
                />
              </div>

              <select
                value={statusFilter}
                onChange={(e) => setStatusFilter(e.target.value)}
                className={`px-3 py-2.5 rounded-lg border text-xs outline-none ${theme.input}`}
              >
                <option value="ALL">Tất cả trạng thái</option>
                <option value="PENDING">Đang chờ</option>
                <option value="SENT">Đã gửi</option>
                <option value="RUNNING">Đang thực thi</option>
                <option value="COMPLETED">Thành công</option>
                <option value="FAILED">Thất bại</option>
                <option value="TIMEOUT">Quá thời gian</option>
              </select>

              <select
                value={typeFilter}
                onChange={(e) => setTypeFilter(e.target.value)}
                className={`px-3 py-2.5 rounded-lg border text-xs outline-none ${theme.input}`}
              >
                <option value="ALL">Tất cả loại lệnh</option>
                <option value="RESTART">Restart</option>
                <option value="SHUTDOWN">Shutdown</option>
                <option value="KILL_PROCESS">Kill Process</option>
              </select>
            </div>
          </div>
        </div>

        {/* HISTORY TABLE */}

        <div className="overflow-x-auto">
          <table className="w-full min-w-[850px] text-left">
            <thead className={theme.tableHead}>
              <tr className="text-[11px] uppercase tracking-wider">
                <th className="px-5 py-4 font-semibold">Mã lệnh</th>
                <th className="px-5 py-4 font-semibold">Client</th>
                <th className="px-5 py-4 font-semibold">Loại lệnh</th>
                <th className="px-5 py-4 font-semibold">Người gửi</th>
                <th className="px-5 py-4 font-semibold">Thời gian</th>
                <th className="px-5 py-4 font-semibold">Trạng thái</th>
                <th className="px-5 py-4 font-semibold text-right">Chi tiết</th>
              </tr>
            </thead>

            <tbody>
              {loading ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-14 text-center ${theme.muted}`}
                  >
                    <Loader2
                      size={25}
                      className="animate-spin mx-auto mb-3 text-cyan-500"
                    />

                    <span className="text-sm">
                      Đang tải lịch sử lệnh...
                    </span>
                  </td>
                </tr>
              ) : filteredCommands.length === 0 ? (
                <tr>
                  <td
                    colSpan={7}
                    className={`py-14 text-center ${theme.muted}`}
                  >
                    <History size={30} className="mx-auto mb-3 opacity-40" />

                    <p className="text-sm font-medium">
                      Chưa có dữ liệu lệnh phù hợp
                    </p>

                    <p className="text-xs mt-1">
                      Thử thay đổi bộ lọc hoặc gửi một lệnh quản trị mới.
                    </p>
                  </td>
                </tr>
              ) : (
                filteredCommands.map((item) => {
                  const status = STATUS_CONFIG[item.status];

                  return (
                    <tr
                      key={item.commandId}
                      className={`border-t ${theme.divider} ${theme.cardHover} transition-colors`}
                    >
                      <td className="px-5 py-4">
                        <span className="font-mono text-xs font-bold text-cyan-500">
                          #{item.commandId}
                        </span>
                      </td>

                      <td className="px-5 py-4">
                        <div className={`text-sm font-semibold ${theme.heading}`}>
                          {clients.find(
                            (client) => client.clientId === item.clientId
                          )?.hostname || item.clientId}
                        </div>

                        <div className={`text-[10px] mt-1 font-mono ${theme.muted}`}>
                          {item.clientId}
                        </div>
                      </td>

                      <td className="px-5 py-4">
                        <span className={`text-xs font-semibold ${theme.heading}`}>
                          {commandLabel(item.commandType)}
                        </span>

                        {item.commandType === 'KILL_PROCESS' && (
                          <div className={`text-[10px] mt-1 font-mono ${theme.muted}`}>
                            PID: {(() => {
                              try {
                                const data = JSON.parse(item.parameters || '{}');
                                return data.pid ?? '—';
                              } catch {
                                return '—';
                              }
                            })()}
                          </div>
                        )}
                      </td>

                      <td className={`px-5 py-4 text-xs ${theme.muted}`}>
                        {item.requestedBy || '—'}
                      </td>

                      <td className={`px-5 py-4 text-xs ${theme.muted}`}>
                        {formatDate(item.createdAt)}
                      </td>

                      <td className="px-5 py-4">
                        <span
                          className={`inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full border text-[10px] font-bold ${
                            isDark ? status.color : status.lightColor
                          }`}
                        >
                          {item.status === 'RUNNING' && (
                            <Loader2 size={11} className="animate-spin" />
                          )}

                          {item.status === 'COMPLETED' && (
                            <CheckCircle2 size={11} />
                          )}

                          {item.status === 'FAILED' && (
                            <XCircle size={11} />
                          )}

                          {item.status === 'PENDING' && (
                            <Clock3 size={11} />
                          )}

                          {status.label}
                        </span>
                      </td>

                      <td className="px-5 py-4 text-right">
                        <button
                          onClick={() => setSelectedDetail(item)}
                          className="px-3 py-2 rounded-lg text-xs font-semibold text-cyan-500 hover:bg-cyan-500/10 transition-colors"
                        >
                          Xem chi tiết
                        </button>
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        <div className={`px-5 py-3 border-t ${theme.divider} flex flex-col sm:flex-row justify-between gap-2`}>
          <span className={`text-xs ${theme.muted}`}>
            Hiển thị {filteredCommands.length} / {commands.length} lệnh đã tải
          </span>

          <span className={`text-xs ${theme.muted}`}>
            Tự động cập nhật mỗi 5 giây
          </span>
        </div>
      </section>

      {/* =================================================
          COMMAND DETAIL MODAL
      ================================================= */}

      {selectedDetail && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm"
          onMouseDown={(e) => {
            if (e.target === e.currentTarget) {
              setSelectedDetail(null);
            }
          }}
        >
          <div className={`w-full max-w-2xl rounded-2xl border shadow-2xl overflow-hidden ${theme.card}`}>
            <div className={`p-5 border-b flex items-center justify-between ${theme.divider}`}>
              <div className="flex items-center gap-3">
                <div className="p-2.5 rounded-xl bg-cyan-500/10 text-cyan-500">
                  <Terminal size={20} />
                </div>

                <div>
                  <h3 className={`font-bold ${theme.heading}`}>
                    Chi tiết lệnh #{selectedDetail.commandId}
                  </h3>

                  <p className={`text-xs mt-1 ${theme.muted}`}>
                    Thông tin thực thi từ Server và Agent
                  </p>
                </div>
              </div>

              <button
                onClick={() => setSelectedDetail(null)}
                className={`p-2 rounded-lg ${theme.cardHover}`}
              >
                <X size={19} />
              </button>
            </div>

            <div className="p-5 space-y-4">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                {[
                  ['Client ID', selectedDetail.clientId],
                  ['Loại lệnh', commandLabel(selectedDetail.commandType)],
                  ['Người gửi', selectedDetail.requestedBy || '—'],
                  [
                    'Trạng thái',
                    STATUS_CONFIG[selectedDetail.status]?.label ||
                      selectedDetail.status,
                  ],
                  ['Thời điểm tạo', formatDate(selectedDetail.createdAt)],
                  ['Thời điểm gửi', formatDate(selectedDetail.sentAt)],
                  ['Bắt đầu thực thi', formatDate(selectedDetail.startedAt)],
                  ['Hoàn thành', formatDate(selectedDetail.completedAt)],
                ].map(([label, value]) => (
                  <div
                    key={label}
                    className={`p-3 rounded-xl border ${theme.divider} ${isDark ? 'bg-slate-950/50' : 'bg-slate-50'}`}
                  >
                    <p className={`text-[10px] uppercase font-bold tracking-wider ${theme.muted}`}>
                      {label}
                    </p>

                    <p className={`mt-2 text-sm font-medium break-all ${theme.heading}`}>
                      {value}
                    </p>
                  </div>
                ))}
              </div>

              {selectedDetail.parameters && (
                <div>
                  <p className={`text-xs font-bold mb-2 ${theme.muted}`}>
                    THAM SỐ LỆNH
                  </p>

                  <pre className={`p-4 rounded-xl border text-xs font-mono whitespace-pre-wrap break-all ${theme.terminal} text-cyan-400`}>
                    {selectedDetail.parameters}
                  </pre>
                </div>
              )}

              <div>
                <p className={`text-xs font-bold mb-2 ${theme.muted}`}>
                  KẾT QUẢ TỪ AGENT
                </p>

                <pre
                  className={`p-4 rounded-xl border text-xs font-mono whitespace-pre-wrap break-words max-h-52 overflow-y-auto ${
                    theme.terminal
                  } ${
                    selectedDetail.status === 'FAILED'
                      ? 'text-rose-400'
                      : 'text-emerald-400'
                  }`}
                >
                  {selectedDetail.result ||
                    selectedDetail.errorMessage ||
                    'Agent chưa gửi kết quả thực thi.'}
                </pre>
              </div>

              {selectedDetail.errorMessage && selectedDetail.result && (
                <div className="p-3 rounded-xl bg-rose-500/10 border border-rose-500/20 text-rose-500 text-xs">
                  <div className="flex items-center gap-2 font-bold mb-1">
                    <AlertTriangle size={15} />
                    Thông báo lỗi
                  </div>

                  {selectedDetail.errorMessage}
                </div>
              )}
            </div>

            <div className={`p-4 border-t flex justify-end ${theme.divider}`}>
              <button
                onClick={() => setSelectedDetail(null)}
                className="px-5 py-2.5 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-white text-sm font-semibold"
              >
                Đóng
              </button>
            </div>
          </div>
        </div>
      )}

      {/* =================================================
          THANH HÀNH ĐỘNG NỔI KHI ĐÃ CHỌN TIẾN TRÌNH
      ================================================= */}

      {killPhase === 'closed' && selectedPids.length > 0 && (
        <div
          className={`fixed bottom-6 left-1/2 -translate-x-1/2 z-40 flex items-center gap-3 px-4 py-3 rounded-2xl border shadow-2xl ${theme.card}`}
        >
          <span className={`text-sm font-semibold ${theme.heading}`}>
            Đã chọn {selectedPids.length} tiến trình
          </span>

          <button
            onClick={() => setSelectedPids([])}
            className={`px-3 py-2 rounded-lg border text-xs font-medium ${theme.divider} ${theme.cardHover}`}
          >
            Bỏ chọn
          </button>

          <button
            onClick={() => openKillDialog(selectedPids)}
            disabled={selectedClient?.status !== 'ONLINE'}
            className="flex items-center gap-2 px-4 py-2 rounded-lg bg-rose-600 hover:bg-rose-500 text-white text-xs font-semibold disabled:opacity-40 disabled:cursor-not-allowed"
          >
            <Trash2 size={14} />
            Kết thúc {selectedPids.length} tiến trình
          </button>
        </div>
      )}

      {/* =================================================
          HỘP THOẠI XÁC NHẬN / THEO DÕI KẾT THÚC TIẾN TRÌNH
      ================================================= */}

      {killPhase !== 'closed' && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60"
          onClick={closeKillDialog}
        >
          <div
            onClick={(e) => e.stopPropagation()}
            className={`w-full max-w-2xl max-h-[85vh] flex flex-col rounded-2xl border shadow-2xl ${theme.card}`}
          >
            <div className={`p-5 border-b flex items-start gap-3 ${theme.divider}`}>
              <div className="p-2 rounded-lg bg-rose-500/10 text-rose-500">
                <Trash2 size={20} />
              </div>

              <div className="flex-1 min-w-0">
                <h3 className={`font-bold ${theme.heading}`}>
                  {killPhase === 'confirm'
                    ? `Kết thúc ${killItems.length} tiến trình?`
                    : killPhase === 'running'
                      ? 'Đang kết thúc tiến trình...'
                      : 'Kết quả kết thúc tiến trình'}
                </h3>

                <p className={`text-xs mt-1 ${theme.muted}`}>
                  Máy: {selectedClient?.hostname || selectedClientId}
                  {killPhase === 'done' && (
                    <>
                      {' · '}
                      Thành công{' '}
                      {killItems.filter((item) => item.status === 'ok').length}
                      {' / '}
                      {killItems.length}
                    </>
                  )}
                </p>
              </div>

              {killPhase !== 'running' && (
                <button onClick={closeKillDialog} className={theme.muted}>
                  <X size={18} />
                </button>
              )}
            </div>

            <div className="flex-1 overflow-y-auto p-5 space-y-4">
              {killPhase === 'confirm' && killWarnings.length > 0 && (
                <div
                  className={`p-3 rounded-xl border text-xs space-y-1.5 ${
                    isDark
                      ? 'border-amber-500/30 bg-amber-500/5 text-amber-300'
                      : 'border-amber-200 bg-amber-50 text-amber-800'
                  }`}
                >
                  {killWarnings.map((warning) => (
                    <div key={warning} className="flex items-start gap-2">
                      <AlertTriangle size={14} className="shrink-0 mt-0.5" />
                      <span>{warning}</span>
                    </div>
                  ))}
                </div>
              )}

              {killPhase === 'confirm' && (
                <p className={`text-xs ${theme.muted}`}>
                  Agent sẽ gửi SIGTERM, nếu tiến trình không thoát sẽ dùng
                  SIGKILL rồi kiểm tra lại. Hành động này không thể hoàn tác.
                </p>
              )}

              <ul className="space-y-2">
                {killItems.map((item) => (
                  <li
                    key={item.pid}
                    className={`flex items-start gap-3 p-3 rounded-xl border ${theme.divider}`}
                  >
                    <div className="mt-0.5 shrink-0">
                      {killPhase === 'confirm' ? (
                        <Terminal size={16} className={theme.muted} />
                      ) : item.status === 'ok' ? (
                        <CheckCircle2 size={16} className="text-emerald-500" />
                      ) : item.status === 'fail' ? (
                        <XCircle size={16} className="text-rose-500" />
                      ) : (
                        <Loader2 size={16} className="animate-spin text-cyan-500" />
                      )}
                    </div>

                    <div className="flex-1 min-w-0">
                      <p className={`text-sm font-semibold break-all ${theme.heading}`}>
                        {item.name}
                        <span className="ml-2 font-mono text-xs font-bold text-cyan-500">
                          PID {item.pid}
                        </span>
                      </p>

                      {killPhase !== 'confirm' && item.message && (
                        <p
                          className={`text-xs mt-1 break-words ${
                            item.status === 'fail'
                              ? 'text-rose-500'
                              : item.status === 'ok'
                                ? 'text-emerald-500'
                                : theme.muted
                          }`}
                        >
                          {item.message}
                        </p>
                      )}
                    </div>

                    {killPhase === 'confirm' && (
                      <button
                        onClick={() =>
                          setKillItems((items) =>
                            items.filter((value) => value.pid !== item.pid)
                          )
                        }
                        className={`${theme.muted} hover:text-rose-500`}
                        aria-label={`Bỏ ${item.name} khỏi danh sách`}
                      >
                        <X size={15} />
                      </button>
                    )}
                  </li>
                ))}
              </ul>
            </div>

            <div className={`p-4 border-t flex items-center justify-end gap-2 ${theme.divider}`}>
              {killPhase === 'confirm' && (
                <>
                  <button
                    onClick={closeKillDialog}
                    className={`px-4 py-2.5 rounded-lg border text-sm font-medium ${theme.divider} ${theme.cardHover}`}
                  >
                    Hủy
                  </button>

                  <button
                    onClick={() => void executeKill()}
                    disabled={killItems.length === 0}
                    className="flex items-center gap-2 px-4 py-2.5 rounded-lg bg-rose-600 hover:bg-rose-500 text-white text-sm font-semibold disabled:opacity-40 disabled:cursor-not-allowed"
                  >
                    <ShieldAlert size={16} />
                    Xác nhận kết thúc {killItems.length} tiến trình
                  </button>
                </>
              )}

              {killPhase === 'running' && (
                <button
                  disabled
                  className="flex items-center gap-2 px-4 py-2.5 rounded-lg bg-slate-600 text-white text-sm font-semibold opacity-60"
                >
                  <Loader2 size={16} className="animate-spin" />
                  Đang xử lý...
                </button>
              )}

              {killPhase === 'done' && (
                <>
                  {killItems.some((item) => item.status === 'fail') && (
                    <button
                      onClick={retryFailedKills}
                      className="px-4 py-2.5 rounded-lg border border-rose-500/40 text-rose-500 text-sm font-semibold hover:bg-rose-500/10"
                    >
                      Thử lại tiến trình thất bại
                    </button>
                  )}

                  <button
                    onClick={closeKillDialog}
                    className="px-5 py-2.5 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-white text-sm font-semibold"
                  >
                    Đóng
                  </button>
                </>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}