import 'dart:typed_data';
import 'dart:async';
import 'dart:io';

import 'package:file_picker/file_picker.dart';
import 'package:flutter/material.dart';

import '../emu/frame_view.dart';
import '../emu/game_screen.dart';
import '../emu/net.dart';
import '../emu/session.dart';
import '../emu/store.dart';
import '../icons.dart';
import '../theme.dart';
import 'floating.dart';
import 'sync_local.dart';
import '../widgets.dart';

/// Tab "Giả lập": giống bản Android — giả lập J2ME chạy ngay trên máy từ JAR trong Kho JAR thiết bị.
class EmulatorScreen extends StatefulWidget {
  final VoidCallback? onOpenRentals, onOpenJars;
  const EmulatorScreen({super.key, this.onOpenRentals, this.onOpenJars});
  @override
  State<EmulatorScreen> createState() => _EmulatorScreenState();
}

class _EmulatorScreenState extends State<EmulatorScreen> {
  List<LocalInstance> list = [];
  bool loaded = false;
  String? notice;
  Timer? _nt;
  Future<void> _saving = Future<void>.value();
  final _scroll = ScrollController();
  final _viewportKey = GlobalKey();
  final _syncActionsKey = GlobalKey();
  final Set<String> _starting = {};
  final Set<String> _livePreviews = {};
  final Set<String> checked = {};
  bool _syncAbove = false;
  bool _measurePending = false;
  bool _openingLive = false;

  @override
  void initState() {
    super.initState();
    _load();
    _scroll.addListener(_measureSyncActions);
    EmuRuntime.changed.addListener(_tick);
    LocalFloats.windows.addListener(_tick);
  }

  @override
  void dispose() {
    EmuRuntime.changed.removeListener(_tick);
    LocalFloats.windows.removeListener(_tick);
    _scroll.dispose();
    _nt?.cancel();
    super.dispose();
  }

  void _tick() {
    if (!mounted) return;
    setState(() {
      _livePreviews.removeWhere((id) => !_starting.contains(id) && !EmuRuntime.sessions.containsKey(id));
      checked.removeWhere((id) => EmuRuntime.modeOf(id) != 'hidden' ||
          LocalFloats.windows.value.any((window) => window.id == id));
    });
  }

  void _measureSyncActions() {
    if (_measurePending) return;
    _measurePending = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _measurePending = false;
      if (!mounted || !_scroll.hasClients) return;
      final row = _syncActionsKey.currentContext?.findRenderObject();
      final viewport = _viewportKey.currentContext?.findRenderObject();
      if (row is! RenderBox || !row.hasSize || viewport is! RenderBox) return;
      final bottom = row.localToGlobal(Offset(0, row.size.height), ancestor: viewport).dy;
      final above = bottom <= 0;
      if (_syncAbove != above) setState(() => _syncAbove = above);
    });
  }

  Future<void> _load() async {
    final l = await EmuStore.listInstances();
    if (mounted) setState(() { list = l; loaded = true; });
  }

  void _persist(List<LocalInstance> l) {
    setState(() => list = l);
    _saving = _saving.then((_) => EmuStore.saveInstances(l)).catchError((Object error) {
      if (mounted) _notice('Không lưu được danh sách giả lập');
    });
  }

  void _notice(String m) {
    _nt?.cancel();
    setState(() => notice = m);
    _nt = Timer(const Duration(milliseconds: 3500), () { if (mounted) setState(() => notice = null); });
  }

  Future<void> _start(LocalInstance inst) async {
    if (EmuRuntime.sessions.containsKey(inst.id) || !_starting.add(inst.id)) return;
    setState(() {});
    try {
      final jars = await EmuStore.listJars();
      if (!mounted) return;
      final index = list.indexWhere((candidate) => candidate.id == inst.id);
      if (index < 0 || list[index].jarId != inst.jarId ||
          EmuRuntime.sessions.containsKey(inst.id)) {
        return;
      }
      if (!jars.any((j) => j.id == inst.jarId)) {
        _notice('Chưa chọn file JAR. Hãy mở Kho JAR để chọn game.');
        return;
      }
      final started = list[index].copy(lastPlayed: DateTime.now().millisecondsSinceEpoch);
      _persist([...list]..[index] = started);
      final session = EmuRuntime.open(started, foreground: false);
      void reportStartup() {
        if (!session.ready && !session.stopped) return;
        session.removeListener(reportStartup);
        if (mounted && session.error) _notice(session.status);
      }
      session.addListener(reportStartup);
    } finally {
      _starting.remove(inst.id);
      if (mounted) {
        setState(() {
          if (!EmuRuntime.sessions.containsKey(inst.id)) _livePreviews.remove(inst.id);
        });
      }
    }
  }

  Future<void> _openLive(LocalInstance inst) async {
    if (_openingLive || !EmuRuntime.sessions.containsKey(inst.id)) return;
    _openingLive = true;
    try {
      LocalFloats.close(inst.id);
      await Navigator.push<void>(context, MaterialPageRoute(
        builder: (_) => LocalGameScreen(
          inst: inst,
          onConfig: () => _config(list.firstWhere((item) => item.id == inst.id, orElse: () => inst)),
        ),
      ));
    } finally {
      _openingLive = false;
    }
  }

  void _primaryAction(LocalInstance inst) {
    if (EmuRuntime.sessions.containsKey(inst.id)) {
      unawaited(_openLive(inst));
    } else {
      unawaited(_start(inst));
    }
  }

  void _togglePreview(LocalInstance inst) {
    if (_livePreviews.contains(inst.id)) {
      setState(() => _livePreviews.remove(inst.id));
      return;
    }
    setState(() => _livePreviews.add(inst.id));
    if (!EmuRuntime.sessions.containsKey(inst.id)) unawaited(_start(inst));
  }

  Future<LocalInstance?> _config(LocalInstance? inst) async {
    final r = await showModalBottomSheet<LocalInstance>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      backgroundColor: Jp.surface,
      builder: (_) => _ConfigSheet(initial: inst),
    );
    if (r == null || !mounted) return null;
    if (inst != null && inst.jarId != r.jarId) {
      // Đổi JAR: ảnh chụp màn hình cũ không còn đúng game
      try {
        final f = await EmuStore.shot(r.id);
        if (f.existsSync()) await f.delete();
      } catch (_) {}
    }
    if (EmuRuntime.sessions.containsKey(r.id)) {
      EmuRuntime.close(r.id); // cấu hình đổi (JAR/kích thước...) → chạy lại bằng cấu hình mới
      LocalFloats.close(r.id);
    }
    _persist(list.any((e) => e.id == r.id) ? list.map((e) => e.id == r.id ? r : e).toList() : [...list, r]);
    _notice(inst != null ? 'Đã lưu cấu hình ${r.name}' : 'Đã tạo ${r.name}');
    return r;
  }

  Future<void> _jarStore() async {
    await showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      backgroundColor: Jp.bgFaint,
      builder: (_) => _JarStoreSheet(instances: list, onChanged: _notice),
    );
  }

  Future<void> _menu(LocalInstance inst) async {
    final session = EmuRuntime.sessions[inst.id];
    final v = await showDialog<String>(
      context: context,
      builder: (c) {
        Widget entry(String key, String label, JpIconData icon, {bool danger = false}) => InkWell(
              borderRadius: BorderRadius.circular(8),
              onTap: () => Navigator.pop(c, key),
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: 11, horizontal: 4),
                child: Row(children: [
                  JpIcon(icon, size: 18, color: danger ? Jp.danger : Jp.primary),
                  const SizedBox(width: 12),
                  Text(label, style: TextStyle(fontSize: 14, color: danger ? Jp.danger : Jp.text)),
                ]),
              ),
            );
        return AlertDialog(
          backgroundColor: Jp.surface,
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
          title: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Text(inst.name, style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: Jp.text)),
            Text('${inst.jarName} · ${inst.width}×${inst.height}', style: TextStyle(fontSize: 12, color: Jp.muted)),
          ]),
          content: Column(mainAxisSize: MainAxisSize.min, children: [
            entry('open', session == null ? 'Khởi động' : 'Xem', JpIcons.play),
            entry('config', 'Cấu hình (kích thước, JAR…)', JpIcons.tune),
            entry('proxy', inst.proxy != null ? 'Proxy (${inst.proxy!.label})' : 'Proxy', JpIcons.globe),
            if (session != null)
              entry('stop', 'Tắt J2ME', JpIcons.power, danger: true),
            if (inst.jarId.isNotEmpty)
              entry('clear-data', 'Xóa dữ liệu game', JpIcons.trash, danger: true),
            entry('delete', 'Xóa giả lập', JpIcons.trash, danger: true),
          ]),
          actions: [TextButton(onPressed: () => Navigator.pop(c), child: Text('Đóng', style: TextStyle(color: Jp.muted)))],
        );
      },
    );
    if (v == null || !mounted) return;
    switch (v) {
      case 'open':
        _primaryAction(inst);
        break;
      case 'stop':
        final ok = await confirmDialog(context, 'Tắt J2ME?', 'Dừng giả lập "${inst.name}".', ok: 'Tắt J2ME', danger: true);
        if (ok && mounted && identical(EmuRuntime.sessions[inst.id], session)) {
          LocalFloats.close(inst.id);
          EmuRuntime.close(inst.id);
        }
        break;
      case 'config':
        _config(inst);
        break;
      case 'proxy':
        final r = await showDialog<_ProxyResult>(context: context, builder: (_) => _ProxyDialog(name: inst.name, current: inst.proxy));
        if (r == null || !mounted) return;
        _persist(list.map((e) => e.id == inst.id ? e.copy(proxy: r.proxy, clearProxy: r.proxy == null) : e).toList());
        _notice((r.proxy == null ? 'Đã xóa proxy của ${inst.name}' : 'Đã lưu proxy ${r.proxy!.label}') + (EmuRuntime.sessions.containsKey(inst.id) ? ' · áp dụng khi chạy lại game' : ''));
        break;
      case 'clear-data':
        final ok = await confirmLocalGameDataClear(context, inst);
        if (!ok || !mounted) return;
        LocalFloats.close(inst.id);
        try {
          await EmuRuntime.clearData(inst);
          if (mounted) _notice('Đã xóa dữ liệu game của ${inst.name}');
        } catch (_) {
          if (mounted) _notice('Không xóa được dữ liệu game');
        }
        break;
      case 'delete':
        final ok = await confirmDialog(context, 'Xóa giả lập?', 'Xóa "${inst.name}" cùng dữ liệu lưu game trên máy. Không thể hoàn tác.', ok: 'Xóa', danger: true);
        if (!ok || !mounted) return;
        EmuRuntime.close(inst.id);
        EmuStore.deleteInstance(inst.id);
        _persist(list.where((e) => e.id != inst.id).toList());
        _notice('Đã xóa ${inst.name}');
        break;
    }
  }

  void _viewSync(List<String> ids) {
    if (ids.isEmpty) return;
    Navigator.push<void>(context, MaterialPageRoute(builder: (_) => LocalSyncScreen(ids: ids)));
  }

  Widget _syncButtons(List<String> picked, List<String> running, {bool compact = false}) {
    final style = ButtonStyle(
      padding: const WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: 6)),
      minimumSize: WidgetStatePropertyAll(Size(0, compact ? 30 : 36)),
      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      textStyle: WidgetStatePropertyAll(TextStyle(fontSize: compact ? 11 : 12, fontWeight: FontWeight.w600)),
    );
    Widget label(String text) => Text(text, maxLines: 1, overflow: TextOverflow.ellipsis);
    final chosen = OutlinedButton(
      style: style,
      onPressed: picked.isEmpty ? null : () => _viewSync(picked),
      child: label(compact ? 'Đồng bộ đã chọn (${picked.length})' : 'Xem đã chọn (${picked.length})'),
    );
    final all = FilledButton.icon(
      style: style,
      onPressed: running.isEmpty ? null : () => _viewSync(running),
      icon: JpIcon(JpIcons.syncIcon, size: compact ? 13 : 15),
      label: label(compact ? 'Đồng bộ tất cả (${running.length})' : 'Xem tất cả (${running.length})'),
    );
    return compact
        ? Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [chosen, const SizedBox(height: 4), all])
        : Row(children: [Expanded(child: chosen), const SizedBox(width: 8), Expanded(child: all)]);
  }

  @override
  Widget build(BuildContext context) {
    final floatingIds = LocalFloats.windows.value.map((window) => window.id).toSet();
    final hiddenRunning = [
      for (final i in list)
        if (EmuRuntime.sessions[i.id] case final session?)
          if (session.ready && !session.foreground && !floatingIds.contains(i.id)) i.id,
    ];
    final picked = hiddenRunning.where(checked.contains).toList();
    final running = list.where((e) => EmuRuntime.sessions[e.id]?.ready == true).length;
    final scaled = MediaQuery.textScalerOf(context);
    final detailsHeight = 104 + (scaled.scale(14) - 14).clamp(0.0, 100.0) +
        (scaled.scale(11) - 11).clamp(0.0, 100.0);
    return LayoutBuilder(builder: (context, box) {
      final extent = (box.maxWidth - 34) * 3 / 8 + detailsHeight;
      return Stack(key: _viewportKey, children: [
        NotificationListener<ScrollMetricsNotification>(
          onNotification: (_) {
            _measureSyncActions();
            return false;
          },
          child: CustomScrollView(controller: _scroll, scrollCacheExtent: const ScrollCacheExtent.pixels(0), slivers: [
            SliverToBoxAdapter(child: HeroHeader(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Row(children: [
                  Container(width: 42, height: 42, alignment: Alignment.center, decoration: BoxDecoration(color: Colors.white.withOpacity(0.2), shape: BoxShape.circle), child: const JpIcon(JpIcons.gamepad, size: 22, color: Colors.white)),
                  const SizedBox(width: 12),
                  Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    Text('Chạy trên máy', style: TextStyle(color: Colors.white.withOpacity(0.75), fontSize: 12)),
                    const Text('Giả lập J2ME', style: TextStyle(color: Colors.white, fontSize: 17, fontWeight: FontWeight.w700)),
                  ]),
        ),
                const ThemeToggle(),
              ]),
              const SizedBox(height: 14),
              Padding(
                padding: const EdgeInsets.only(right: 8),
                child: Row(crossAxisAlignment: CrossAxisAlignment.end, children: [
                  Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    Text('Giả lập', style: TextStyle(color: Colors.white.withOpacity(0.8), fontSize: 13)),
                    Text('${list.length}', style: const TextStyle(color: Colors.white, fontSize: 34, fontWeight: FontWeight.w900)),
                    Text(running > 0 ? '$running đang chạy' : 'Chạy JAR trên máy', style: const TextStyle(color: Jp.highlight, fontSize: 12, fontWeight: FontWeight.w600)),
                  ])),
                  OutlineButton2('Kho JAR', _jarStore, icon: JpIcons.toolJar, height: 40, color: Colors.white),
                  const SizedBox(width: 6),
                  PrimaryButton('Tạo giả lập', () => _config(null), icon: JpIcons.add, container: Colors.white, content: Jp.primary, height: 40, fontSize: 12),
                ]),
              ),
            ]),
          )),
          SliverToBoxAdapter(child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 14, 16, 0),
            child: Row(children: [
              Flexible(child: Text('Giả lập trên máy của bạn', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: Jp.text))),
              const SizedBox(width: 8),
              Container(padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 3), decoration: BoxDecoration(color: Jp.primarySoft, borderRadius: BorderRadius.circular(99)), child: Text('${list.length}', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Jp.primary))),
            ]),
          )),
          SliverToBoxAdapter(child: Padding(
            key: _syncActionsKey,
            padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
            child: _syncButtons(picked, hiddenRunning),
          )),
          if (!loaded)
            const SliverToBoxAdapter(child: Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator(color: Jp.primary))))
          else if (list.isEmpty)
            SliverToBoxAdapter(child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12),
              child: Container(
                width: double.infinity,
                padding: const EdgeInsets.symmetric(vertical: 26, horizontal: 16),
                decoration: BoxDecoration(color: Jp.surface, borderRadius: BorderRadius.circular(12), border: Border.all(color: Jp.line)),
                child: Column(children: [
                  Container(width: 48, height: 48, decoration: BoxDecoration(color: Jp.primarySoft, borderRadius: BorderRadius.circular(12)), child: const Center(child: JpIcon(JpIcons.gamepad, size: 24, color: Jp.primary))),
                  const SizedBox(height: 10),
                  Text('Chưa có giả lập nào', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: Jp.text)),
                  const SizedBox(height: 2),
                  Text('Tạo giả lập, chọn file JAR trên máy và chơi ngay — không cần thuê phiên.', textAlign: TextAlign.center, style: TextStyle(fontSize: 12, color: Jp.muted)),
                  const SizedBox(height: 14),
                  PrimaryButton('Tạo giả lập', () => _config(null), icon: JpIcons.add, height: 36, fontSize: 13),
                ]),
              ),
            ))
          else
            SliverPadding(
              padding: const EdgeInsets.symmetric(horizontal: 12),
              sliver: SliverGrid(
                gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(crossAxisCount: 2, crossAxisSpacing: 10, mainAxisSpacing: 10, mainAxisExtent: extent),
                delegate: SliverChildBuilderDelegate((context, index) {
                  final inst = list[index];
                  return _InstanceCard(
                    inst,
                    key: ValueKey(inst.id),
                    session: EmuRuntime.sessions[inst.id],
                    starting: _starting.contains(inst.id),
                    livePreview: _livePreviews.contains(inst.id),
                    floating: floatingIds.contains(inst.id),
                    onOpen: () => _primaryAction(inst),
                    onMenu: () => _menu(inst),
                      onPreview: () => _togglePreview(inst),
                    checked: checked.contains(inst.id),
                    onCheck: (value) => setState(() {
                      if (value) {
                        checked.add(inst.id);
                      } else {
                        checked.remove(inst.id);
                      }
                    }),
                  );
                },
                  childCount: list.length,
                  addAutomaticKeepAlives: false,
                  findChildIndexCallback: (key) {
                    if (key is! ValueKey<String>) return null;
                    final index = list.indexWhere((inst) => inst.id == key.value);
                    return index < 0 ? null : index;
                  },
                ),
              ),
            ),
          SliverToBoxAdapter(child: SizedBox(height: hiddenRunning.isEmpty ? 28 : 94)),
        ])),
        if (_syncAbove && hiddenRunning.isNotEmpty)
          Positioned(
            key: const ValueKey('local-floating-sync'),
            bottom: 12,
            right: 12,
            width: 164,
            child: Material(
              color: Jp.surface,
              elevation: 6,
              borderRadius: BorderRadius.circular(8),
              child: Padding(
                padding: const EdgeInsets.all(4),
                child: _syncButtons(picked, hiddenRunning, compact: true),
              ),
            ),
          ),
        if (notice != null)
          Positioned(
            top: topInset(context) + 8, right: 10, left: 40,
            child: Align(
              alignment: Alignment.topRight,
              child: Container(
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
                decoration: BoxDecoration(color: const Color(0xFF14365D), borderRadius: BorderRadius.circular(10), boxShadow: const [BoxShadow(color: Color(0x33000000), blurRadius: 6)]),
                child: Text(notice!, style: const TextStyle(color: Colors.white, fontSize: 13)),
              ),
            ),
          ),
      ]);
    });
  }
}

class _InstanceCard extends StatefulWidget {
  final LocalInstance inst;
  final EmuSession? session;
  final VoidCallback onOpen, onMenu, onPreview;
  final bool checked, starting, livePreview, floating;
  final void Function(bool) onCheck;
  const _InstanceCard(
    this.inst, {
    super.key,
    required this.session,
    required this.starting,
    required this.livePreview,
    required this.floating,
    required this.onPreview,
    required this.onOpen,
    required this.onMenu,
    required this.checked,
    required this.onCheck,
  });
  @override
  State<_InstanceCard> createState() => _InstanceCardState();
}

class _InstanceCardState extends State<_InstanceCard> {
  File? icon;
  Uint8List? shot;
  int _fileRequest = 0;

  @override
  void initState() {
    super.initState();
    _files();
    EmuRuntime.changed.addListener(_files);
  }

  @override
  void dispose() {
    EmuRuntime.changed.removeListener(_files);
    super.dispose();
  }

  @override
  void didUpdateWidget(covariant _InstanceCard old) {
    super.didUpdateWidget(old);
    if (old.inst.jarId != widget.inst.jarId) {
      shot = null;
      icon = null;
      _files();
    }
  }

  Future<void> _files() async {
    final request = ++_fileRequest;
    final i = widget.inst;
    final s = await EmuStore.shot(i.id);
    final ic = i.jarId.isEmpty ? null : await EmuStore.iconFile(i.jarId);
    Uint8List? bytes;
    try { bytes = s.existsSync() ? await s.readAsBytes() : null; } catch (_) {}
    if (mounted && request == _fileRequest) {
      setState(() { shot = bytes; icon = (ic != null && ic.existsSync()) ? ic : null; });
    }
  }

  @override
  Widget build(BuildContext context) {
    final inst = widget.inst;
    final session = widget.session;
    final running = session?.ready == true;
    final hidden = running && !session!.foreground && !widget.floating;
    final status = widget.starting || (session != null && !running)
        ? 'Đang khởi động'
        : hidden
            ? 'Chạy ẩn'
            : running
                ? (widget.floating ? 'Cửa sổ nổi' : 'Đang chạy')
                : 'Đã dừng';
    final Widget poster;
    if (shot case final bytes?) {
      poster = Image.memory(bytes, fit: BoxFit.contain, filterQuality: FilterQuality.none, gaplessPlayback: true);
    } else if (icon case final file?) {
      poster = Center(child: Image.file(file, width: 56, height: 56, filterQuality: FilterQuality.none));
    } else {
      poster = FractionallySizedBox(
        widthFactor: .7,
        child: Opacity(opacity: .35, child: Image.asset('assets/jp_logo.png', fit: BoxFit.contain)),
      );
    }
    Widget badge(String t, {double fs = 10}) => Container(
          padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1),
          decoration: BoxDecoration(color: const Color(0x99000000), borderRadius: BorderRadius.circular(5)),
          child: Text(t, maxLines: 1, style: TextStyle(color: Colors.white, fontSize: fs, fontWeight: FontWeight.w600)),
        );
    return Container(
      decoration: BoxDecoration(color: Jp.surface, borderRadius: BorderRadius.circular(10), border: Border.all(color: Jp.line)),
      clipBehavior: Clip.antiAlias,
      child: Column(children: [
        AspectRatio(
          aspectRatio: 4 / 3,
          child: Stack(fit: StackFit.expand, children: [
            Container(color: Jp.gameBg),
            if (widget.livePreview && session != null)
              ListenableBuilder(
                listenable: session,
                builder: (_, __) => EmuFrameView(session: session, builder: (_) {
                  if (session.hasMidpScreen) {
                    return const Center(child: Padding(
                      padding: EdgeInsets.symmetric(horizontal: 8),
                      child: Text('Bấm Xem để dùng biểu mẫu game', textAlign: TextAlign.center,
                        style: TextStyle(color: Colors.white, fontSize: 11)),
                    ));
                  }
                  if (session.frame.value == null) return poster;
                  return Center(child: AspectRatio(
                    aspectRatio: inst.width / inst.height,
                    child: EmuFramePixels(session),
                  ));
                }),
              )
            else
              poster,
            if (!running && shot != null && icon != null)
              Positioned(left: 44, bottom: 6, child: Container(width: 28, height: 28, padding: const EdgeInsets.all(2), decoration: BoxDecoration(color: const Color(0x99000000), borderRadius: BorderRadius.circular(6)), child: Image.file(icon!, filterQuality: FilterQuality.none))),
            Positioned(left: 6, top: 6, right: hidden ? 42 : 6, child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              StatusPill(status, running ? Jp.success : Jp.muted, white: true),
              if (inst.proxy != null) Padding(padding: const EdgeInsets.only(top: 3), child: badge(inst.proxy!.label, fs: 9)),
            ])),
            if (hidden)
              Positioned(
                right: 4, top: 4,
                child: Tooltip(
                  message: 'Chọn ${inst.name} để đồng bộ',
                  child: Checkbox(
                    value: widget.checked,
                    onChanged: (v) => widget.onCheck(v == true),
                    visualDensity: VisualDensity.compact,
                    materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                    fillColor: WidgetStateProperty.resolveWith(
                      (states) => states.contains(WidgetState.selected) ? Jp.primary : Colors.white,
                    ),
                  ),
                ),
              ),
            Positioned(
              left: 4,
              bottom: 4,
              child: IconButton(
                tooltip: widget.livePreview ? 'Tạm dừng xem live' : 'Phát hình live tại thẻ',
                onPressed: widget.onPreview,
                style: IconButton.styleFrom(
                  foregroundColor: Colors.white,
                  backgroundColor: const Color(0xC0000000),
                  iconSize: 20,
                  minimumSize: const Size(36, 36),
                  padding: EdgeInsets.zero,
                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                ),
                icon: Icon(widget.livePreview ? Icons.pause : Icons.play_arrow),
              ),
            ),
            Positioned(right: 6, bottom: 6, child: badge('${inst.width}×${inst.height}')),
          ]),
        ),
        Padding(
          padding: const EdgeInsets.all(10),
          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Text(inst.name, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: Jp.text)),
            Padding(padding: const EdgeInsets.only(top: 2, bottom: 8), child: Text(inst.jarName.isEmpty ? 'Chưa chọn JAR' : inst.jarName, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 11, color: Jp.muted))),
            Row(children: [
              Expanded(
                child: SizedBox(
                  height: 30,
                  child: FilledButton(
                    onPressed: widget.starting ? null : widget.onOpen,
                    style: FilledButton.styleFrom(
                      padding: const EdgeInsets.symmetric(horizontal: 6),
                      minimumSize: Size.zero,
                      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                      textStyle: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
                    ),
                    child: Text(widget.starting ? 'Đang chờ…' : (session == null ? 'Khởi động' : 'Xem'),
                      maxLines: 1, overflow: TextOverflow.ellipsis),
                  ),
                ),
              ),
              const SizedBox(width: 6),
              SizedBox(
                width: 30, height: 30,
                child: Tooltip(
                  message: 'Chức năng',
                  child: OutlinedButton(
                    onPressed: widget.onMenu,
                    style: OutlinedButton.styleFrom(padding: EdgeInsets.zero, side: BorderSide(color: Jp.lineStrong), shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(8))),
                    child: const JpIcon(JpIcons.more, size: 16, color: Jp.primary),
                  ),
                ),
              ),
            ]),
          ]),
        ),
      ]),
    );
  }
}

Widget _chip(String text, bool on, VoidCallback f, {bool fill = false}) => GestureDetector(
      onTap: f,
      child: Container(
        height: 30,
        padding: EdgeInsets.symmetric(horizontal: fill ? 2 : 10),
        alignment: Alignment.center,
        decoration: BoxDecoration(color: on ? Jp.primary : Jp.surface, borderRadius: BorderRadius.circular(8), border: Border.all(color: on ? Jp.primary : Jp.lineStrong)),
        child: Text(text, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: fill ? 11 : 12, fontWeight: FontWeight.w600, color: on ? Colors.white : Jp.primary)),
      ),
    );

/// Hộp tạo / sửa giả lập: tên, JAR trong kho thiết bị, kích thước màn hình, hình/giây, âm thanh.
class _ConfigSheet extends StatefulWidget {
  final LocalInstance? initial;
  const _ConfigSheet({this.initial});
  @override
  State<_ConfigSheet> createState() => _ConfigSheetState();
}

class _ConfigSheetState extends State<_ConfigSheet> {
  late final TextEditingController name, w, h, proxyText;
  String proxyType = '';
  bool proxyBusy = false;
  String? proxyMsg;

  Future<void> _testProxy() async {
    final px = LocalProxy.parse(proxyText.text, proxyType);
    if (px == null) {
      setState(() => proxyMsg = 'Proxy sai định dạng. Dùng ip:port hoặc ip:port:user:pass');
      return;
    }
    setState(() { proxyBusy = true; proxyMsg = null; });
    String r;
    try { r = await testProxy(px); } catch (e) { r = 'Lỗi: $e'; }
    if (mounted) setState(() { proxyBusy = false; proxyMsg = r; });
  }
  String jarId = '', jarName = '';
  int fps = 30;
  bool sound = true;
  String? error;

  @override
  void initState() {
    super.initState();
    final i = widget.initial;
    name = TextEditingController(text: i?.name ?? '');
    w = TextEditingController(text: '${i?.width ?? 350}');
    h = TextEditingController(text: '${i?.height ?? 400}');
    jarId = i?.jarId ?? '';
    jarName = i?.jarName ?? '';
    fps = i?.fps ?? 30;
    sound = i?.sound ?? true;
    proxyText = TextEditingController(text: LocalProxy.format(i?.proxy));
    proxyType = i?.proxy?.type ?? '';
  }

  Future<void> _pickJar() async {
    final r = await showModalBottomSheet<DeviceJar>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      backgroundColor: Jp.bgFaint,
      builder: (_) => _JarStoreSheet(instances: const [], selectedId: jarId, selecting: true, onChanged: (_) {}),
    );
    if (r == null) return;
    setState(() {
      jarId = r.id;
      jarName = r.name;
      error = null;
      if (name.text.trim().isEmpty) name.text = r.name.replaceFirst(RegExp(r'\.[^.]*$'), '');
    });
  }

  Future<void> _save() async {
    final ww = int.tryParse(w.text) ?? 0, hh = int.tryParse(h.text) ?? 0;
    final jars = await EmuStore.listJars();
    String? e;
    if (name.text.trim().isEmpty) {
      e = 'Nhập tên giả lập';
    } else if (!jars.any((j) => j.id == jarId && j.compiled)) {
      e = 'Chọn JAR hợp lệ trong kho thiết bị hoặc tải file mới';
    } else if (ww < 96 || ww > 1080 || hh < 96 || hh > 1920) {
      e = 'Kích thước từ 96×96 đến 1080×1920';
    }
    LocalProxy? px;
    if (e == null && proxyType != '' && proxyText.text.trim().isNotEmpty) {
      px = LocalProxy.parse(proxyText.text, proxyType);
      if (px == null) e = 'Proxy sai định dạng. Dùng ip:port hoặc ip:port:user:pass';
    }
    if (e != null) {
      setState(() => error = e);
      return;
    }
    final i = widget.initial;
    if (!mounted) return;
    Navigator.pop(context, LocalInstance(i?.id ?? newId(), name.text.trim(), jarName, ww, hh, fps, sound, i?.joystick ?? true, i?.createdAt ?? DateTime.now().millisecondsSinceEpoch,
        lastPlayed: i?.lastPlayed ?? 0, jarId: jarId, proxy: px));
  }

  Widget _label(String t) => Padding(padding: const EdgeInsets.only(top: 8, bottom: 4), child: Text(t, style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Jp.muted)));

  InputDecoration _dec(String label) => InputDecoration(
        labelText: label,
        isDense: true,
        border: OutlineInputBorder(borderRadius: BorderRadius.circular(10)),
      );

  @override
  Widget build(BuildContext context) {
    final bottom = MediaQuery.of(context).viewInsets.bottom;
    return ConstrainedBox(
      constraints: BoxConstraints(maxHeight: MediaQuery.of(context).size.height * 0.88),
      child: Padding(
        padding: EdgeInsets.only(bottom: bottom),
        child: Column(mainAxisSize: MainAxisSize.min, children: [
          Flexible(
            child: SingleChildScrollView(
              padding: const EdgeInsets.symmetric(horizontal: 18),
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Text(widget.initial == null ? 'Tạo giả lập' : 'Cấu hình giả lập', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: Jp.text)),
                const SizedBox(height: 10),
                TextField(controller: name, maxLength: 40, decoration: _dec('Tên giả lập').copyWith(counterText: '')),
                _label('JAR trong kho thiết bị'),
                InkWell(
                  borderRadius: BorderRadius.circular(9),
                  onTap: _pickJar,
                  child: Container(
                    height: 46,
                    padding: const EdgeInsets.symmetric(horizontal: 11),
                    decoration: BoxDecoration(border: Border.all(color: Jp.lineStrong), borderRadius: BorderRadius.circular(9)),
                    child: Row(children: [
                      const JpIcon(JpIcons.toolJar, size: 17, color: Jp.primary),
                      const SizedBox(width: 8),
                      Expanded(child: Text(jarName.isEmpty ? 'Chọn JAR từ kho thiết bị' : jarName, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 13, color: jarName.isEmpty ? Jp.muted : Jp.text))),
                      Text('›', style: TextStyle(color: Jp.muted, fontSize: 20)),
                    ]),
                  ),
                ),
                _label('Kích thước màn hình'),
                Row(children: [
                  Expanded(child: TextField(controller: w, keyboardType: TextInputType.number, maxLength: 4, decoration: _dec('Rộng').copyWith(counterText: ''))),
                  Padding(padding: const EdgeInsets.symmetric(horizontal: 8), child: Text('×', style: TextStyle(color: Jp.muted))),
                  Expanded(child: TextField(controller: h, keyboardType: TextInputType.number, maxLength: 4, decoration: _dec('Cao').copyWith(counterText: ''))),
                ]),
                _label('Giới hạn hình / giây'),
                Row(children: [
                  for (final f in [15, 30, 60, 0]) ...[
                    if (f != 15) const SizedBox(width: 6),
                    Expanded(child: _chip(f == 0 ? 'Không giới hạn' : '$f', fps == f, () => setState(() => fps = f), fill: true)),
                  ],
                ]),
                _label('Proxy'),
                Row(children: [
                  Expanded(child: _chip('Không', proxyType == '', () => setState(() => proxyType = ''), fill: true)),
                  const SizedBox(width: 6),
                  Expanded(child: _chip('HTTP', proxyType == 'http', () => setState(() => proxyType = 'http'), fill: true)),
                  const SizedBox(width: 6),
                  Expanded(child: _chip('SOCKS5', proxyType == 'socks5', () => setState(() => proxyType = 'socks5'), fill: true)),
                ]),
                if (proxyType != '') ...[
                  const SizedBox(height: 8),
                  TextField(controller: proxyText, maxLength: 250, decoration: _dec('ip:port hoặc ip:port:user:pass').copyWith(counterText: '')),
                  const SizedBox(height: 6),
                  Row(children: [
                    SizedBox(
                      height: 30,
                      child: OutlinedButton(
                        onPressed: proxyBusy ? null : _testProxy,
                        style: OutlinedButton.styleFrom(padding: const EdgeInsets.symmetric(horizontal: 12), side: BorderSide(color: Jp.lineStrong), shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(8))),
                        child: Text(proxyBusy ? 'Đang kiểm tra...' : 'Kiểm tra proxy', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Jp.primary)),
                      ),
                    ),
                  ]),
                  if (proxyMsg != null) Padding(padding: const EdgeInsets.only(top: 6), child: Text(proxyMsg!, style: TextStyle(fontSize: 12, color: proxyMsg!.startsWith('Proxy hoạt động') ? Jp.success : Jp.danger))),
                  if (proxyType == 'socks5') Padding(padding: const EdgeInsets.only(top: 6), child: Text('SOCKS5 áp dụng cho kết nối socket của game. Yêu cầu HTTP của game chỉ đi qua proxy kiểu HTTP.', style: TextStyle(fontSize: 11, color: Jp.muted))),
                ],
                const SizedBox(height: 10),
                InkWell(
                  onTap: () => setState(() => sound = !sound),
                  child: Row(children: [
                    Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                      Text('Âm thanh', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: Jp.text)),
                      Text('Phát nhạc và hiệu ứng của game', style: TextStyle(fontSize: 11, color: Jp.muted)),
                    ])),
                    Switch(value: sound, onChanged: (v) => setState(() => sound = v), activeColor: Colors.white, activeTrackColor: Jp.primary),
                  ]),
                ),
                if (error != null) Padding(padding: const EdgeInsets.only(top: 6), child: Text(error!, style: const TextStyle(color: Jp.danger, fontSize: 12))),
                const SizedBox(height: 8),
              ]),
            ),
          ),
          Padding(
            padding: EdgeInsets.fromLTRB(18, 12, 18, 12 + MediaQuery.of(context).padding.bottom),
            child: Row(children: [
              Expanded(child: OutlineButton2('Hủy', () => Navigator.pop(context), height: 40)),
              const SizedBox(width: 10),
              Expanded(child: PrimaryButton(widget.initial == null ? 'Tạo giả lập' : 'Lưu', _save, height: 40, fontSize: 13)),
            ]),
          ),
        ]),
      ),
    );
  }
}

/// Kho JAR riêng của thiết bị: thêm JAR, kiểm tra hợp lệ, xóa; hoặc chọn một JAR cho giả lập.
class _JarStoreSheet extends StatefulWidget {
  final List<LocalInstance> instances;
  final String selectedId;
  final bool selecting;
  final void Function(String) onChanged;
  const _JarStoreSheet({required this.instances, this.selectedId = '', this.selecting = false, required this.onChanged});
  @override
  State<_JarStoreSheet> createState() => _JarStoreSheetState();
}

class _JarStoreSheetState extends State<_JarStoreSheet> {
  List<DeviceJar> jars = [];
  String? busy, error;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final l = await EmuStore.listJars();
    if (mounted) setState(() => jars = l);
  }

  Future<void> _add() async {
    final r = await FilePicker.platform.pickFiles(type: FileType.any, withData: true);
    final f = r?.files.single;
    if (f == null || f.bytes == null) return;
    if (!f.name.toLowerCase().endsWith('.jar')) {
      setState(() => error = 'Chỉ chọn tệp có đuôi .JAR');
      return;
    }
    setState(() { busy = 'Đang thêm ${f.name}…'; error = null; });
    final item = await EmuStore.importJar(f.name, f.bytes!);
    await _load();
    if (!mounted) return;
    setState(() {
      busy = null;
      if (!item.compiled) error = item.error.isEmpty ? 'Biên dịch thất bại' : item.error;
    });
    if (item.compiled) widget.onChanged('Đã thêm và biên dịch ${item.name}');
  }

  Future<void> _delete(DeviceJar j) async {
    final used = widget.instances.where((e) => e.jarId == j.id).length;
    final ok = await confirmDialog(context, 'Xóa JAR khỏi thiết bị?', 'Xóa file "${j.name}" khỏi kho.${used > 0 ? ' Có $used giả lập đang dùng JAR này và sẽ cần chọn JAR khác.' : ''}', ok: 'Xóa', danger: true);
    if (!ok) return;
    await EmuStore.deleteJar(j.id);
    await _load();
    widget.onChanged('Đã xóa ${j.name} khỏi kho thiết bị');
  }

  String _size(int b) => b >= 1048576 ? '${(b / 1048576).toStringAsFixed(2)} MB' : (b >= 1024 ? '${(b / 1024).toStringAsFixed(1)} KB' : '$b B');

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      height: MediaQuery.of(context).size.height * 0.88,
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          child: Row(children: [
            Container(width: 38, height: 38, decoration: BoxDecoration(color: Jp.primarySoft, borderRadius: BorderRadius.circular(10)), child: const Center(child: JpIcon(JpIcons.toolJar, size: 20, color: Jp.primary))),
            const SizedBox(width: 10),
            Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Text(widget.selecting ? 'Chọn JAR' : 'Kho JAR thiết bị', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: Jp.text)),
              Text('JAR được dùng chung cho các giả lập', style: TextStyle(fontSize: 11, color: Jp.muted)),
            ])),
          ]),
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          child: SizedBox(width: double.infinity, child: PrimaryButton(busy ?? 'Thêm file JAR', busy == null ? _add : null, loading: busy != null, icon: JpIcons.navUpload, height: 40, fontSize: 13)),
        ),
        if (error != null) Padding(padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4), child: Text(error!, style: const TextStyle(color: Jp.danger, fontSize: 12))),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          child: Row(children: [
            Text('JAR đã thêm', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: Jp.text)),
            const SizedBox(width: 8),
            Container(padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2), decoration: BoxDecoration(color: Jp.primarySoft, borderRadius: BorderRadius.circular(99)), child: Text('${jars.length}', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Jp.primary))),
          ]),
        ),
        Expanded(
          child: jars.isEmpty
              ? Padding(
                  padding: const EdgeInsets.all(16),
                  child: Container(
                    width: double.infinity,
                    decoration: BoxDecoration(color: Jp.surface, borderRadius: BorderRadius.circular(12), border: Border.all(color: Jp.line)),
                    child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
                      JpIcon(JpIcons.toolJar, size: 34, color: Jp.muted),
                      const SizedBox(height: 10),
                      Text('Kho JAR thiết bị đang trống', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: Jp.text)),
                      const SizedBox(height: 3),
                      Text('Nhấn Thêm file JAR để chọn từ thư mục trên máy', style: TextStyle(fontSize: 12, color: Jp.muted)),
                    ]),
                  ),
                )
              : ListView.separated(
                  padding: const EdgeInsets.fromLTRB(12, 4, 12, 16),
                  itemCount: jars.length,
                  separatorBuilder: (_, __) => const SizedBox(height: 8),
                  itemBuilder: (_, i) {
                    final j = jars[i];
                    final used = widget.instances.where((e) => e.jarId == j.id).length;
                    return InkWell(
                      borderRadius: BorderRadius.circular(12),
                      onTap: widget.selecting && j.compiled ? () => Navigator.pop(context, j) : null,
                      child: Container(
                        padding: const EdgeInsets.all(10),
                        decoration: BoxDecoration(color: Jp.surface, borderRadius: BorderRadius.circular(12), border: Border.all(color: j.id == widget.selectedId ? Jp.primary : Jp.line)),
                        child: Row(children: [
                          _JarIcon(j.id),
                          const SizedBox(width: 10),
                          Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                            Text(j.name, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: Jp.text)),
                            Text('${_size(j.size)} · ${j.compiled ? 'Thành công' : (j.error.isNotEmpty ? 'Lỗi biên dịch' : 'Đang chờ biên dịch')}', style: TextStyle(fontSize: 11, color: j.error.isNotEmpty ? Jp.danger : Jp.muted)),
                            if (used > 0) Text('Đang dùng cho $used giả lập', style: const TextStyle(fontSize: 10, color: Jp.primary)),
                          ])),
                          if (widget.selecting)
                            JpIcon(j.id == widget.selectedId ? JpIcons.check : JpIcons.chevronRight, size: 19, color: j.id == widget.selectedId ? Jp.success : Jp.primary)
                          else
                            IconButton(onPressed: busy == null ? () => _delete(j) : null, icon: const JpIcon(JpIcons.trash, size: 19, color: Jp.danger)),
                        ]),
                      ),
                    );
                  },
                ),
        ),
      ]),
    );
  }
}

class _JarIcon extends StatefulWidget {
  final String id;
  const _JarIcon(this.id);
  @override
  State<_JarIcon> createState() => _JarIconState();
}

class _JarIconState extends State<_JarIcon> {
  File? f;
  @override
  void initState() {
    super.initState();
    EmuStore.iconFile(widget.id).then((x) { if (mounted && x.existsSync()) setState(() => f = x); });
  }

  @override
  Widget build(BuildContext context) => Container(
        width: 42, height: 42,
        decoration: BoxDecoration(color: Jp.primarySoft, borderRadius: BorderRadius.circular(9)),
        child: Center(child: f != null ? Image.file(f!, width: 34, height: 34, filterQuality: FilterQuality.none) : const JpIcon(JpIcons.toolJar, size: 21, color: Jp.primary)),
      );
}

class _ProxyResult {
  final LocalProxy? proxy;
  _ProxyResult(this.proxy);
}

class _ProxyDialog extends StatefulWidget {
  final String name;
  final LocalProxy? current;
  const _ProxyDialog({required this.name, this.current});
  @override
  State<_ProxyDialog> createState() => _ProxyDialogState();
}

class _ProxyDialogState extends State<_ProxyDialog> {
  late final TextEditingController text = TextEditingController(text: LocalProxy.format(widget.current));
  late String type = widget.current?.type ?? 'http';
  String? error, result;
  bool testing = false;

  Future<void> _test() async {
    final p = LocalProxy.parse(text.text, type);
    if (p == null) {
      setState(() => error = 'Sai định dạng. Dùng ip:port hoặc ip:port:user:pass');
      return;
    }
    setState(() { testing = true; result = null; });
    String r;
    try { r = await testProxy(p); } catch (e) { r = 'Lỗi: $e'; }
    if (mounted) setState(() { testing = false; result = r; });
  }

  @override
  Widget build(BuildContext context) {
    final cur = widget.current;
    return AlertDialog(
      backgroundColor: Jp.surface,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      title: Text('Proxy · ${widget.name}', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: Jp.text)),
      content: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
        Row(children: [
          Container(width: 8, height: 8, decoration: BoxDecoration(color: cur != null ? Jp.success : Jp.muted, shape: BoxShape.circle)),
          const SizedBox(width: 8),
          Expanded(child: Text(cur != null ? 'Đang dùng ${cur.label} (${cur.type == 'socks5' ? 'SOCKS5' : 'HTTP'})' : 'Chưa dùng proxy', style: TextStyle(fontSize: 13, color: Jp.text))),
        ]),
        const SizedBox(height: 8),
        Row(children: [_chip('HTTP', type == 'http', () => setState(() => type = 'http')), const SizedBox(width: 6), _chip('SOCKS5', type == 'socks5', () => setState(() => type = 'socks5'))]),
        const SizedBox(height: 8),
        TextField(
          controller: text,
          maxLength: 250,
          onChanged: (_) => setState(() => error = null),
          decoration: InputDecoration(labelText: 'ip:port:user:pass hoặc ip:port', isDense: true, counterText: '', border: OutlineInputBorder(borderRadius: BorderRadius.circular(10))),
        ),
        const SizedBox(height: 6),
        Text('Để trống rồi Lưu để tắt proxy. Đổi proxy sẽ chạy lại game đang mở.', style: TextStyle(fontSize: 11, color: Jp.muted)),
        const SizedBox(height: 6),
        SizedBox(
          height: 32,
          child: OutlinedButton(
            onPressed: testing ? null : _test,
            style: OutlinedButton.styleFrom(padding: const EdgeInsets.symmetric(horizontal: 12), side: BorderSide(color: Jp.lineStrong), shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(8))),
            child: Text(testing ? 'Đang kiểm tra…' : 'Kiểm tra', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Jp.primary)),
          ),
        ),
        if (result != null) Padding(padding: const EdgeInsets.only(top: 6), child: Text(result!, style: TextStyle(fontSize: 12, color: result!.startsWith('Proxy hoạt động') ? Jp.success : Jp.danger))),
        if (error != null) Padding(padding: const EdgeInsets.only(top: 6), child: Text(error!, style: const TextStyle(fontSize: 12, color: Jp.danger))),
      ]),
      actions: [
        TextButton(onPressed: () => Navigator.pop(context), child: Text('Đóng', style: TextStyle(color: Jp.muted))),
        TextButton(
          onPressed: () {
            if (text.text.trim().isEmpty) {
              Navigator.pop(context, _ProxyResult(null));
              return;
            }
            final p = LocalProxy.parse(text.text, type);
            if (p == null) {
              setState(() => error = 'Sai định dạng. Dùng ip:port hoặc ip:port:user:pass');
            } else {
              Navigator.pop(context, _ProxyResult(p));
            }
          },
          child: const Text('Lưu', style: TextStyle(color: Jp.primary, fontWeight: FontWeight.w600)),
        ),
      ],
    );
  }
}
