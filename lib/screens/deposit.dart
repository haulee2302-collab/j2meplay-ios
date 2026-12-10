import 'dart:async';

import 'package:flutter/material.dart';
import '../icons.dart';
import 'package:flutter/services.dart';

import '../api.dart';
import '../theme.dart';
import '../widgets.dart';

/// Nạp tiền bằng chuyển khoản VietQR (cùng API như bản Android / trang /account/deposit).
Future<bool> showDeposit(BuildContext context) async {
  bool paid = false;
  final r = await showModalBottomSheet<bool>(
    context: context,
    isScrollControlled: true,
    backgroundColor: Jp.surface,
    shape: const RoundedRectangleBorder(borderRadius: BorderRadius.vertical(top: Radius.circular(20))),
    builder: (_) => FractionallySizedBox(heightFactor: 0.92, child: _DepositSheet(onPaid: () => paid = true)),
  );
  return paid || r == true;
}

class _DepositSheet extends StatefulWidget {
  final VoidCallback onPaid;
  const _DepositSheet({required this.onPaid});
  @override
  State<_DepositSheet> createState() => _DepositSheetState();
}

class _DepositSheetState extends State<_DepositSheet> {
  Map<String, dynamic>? data;
  String? error, copied;
  bool creating = true;
  int sinceId = 0;
  int balance = Api.instance.user?.balance ?? 0;
  bool checking = false;
  String checkMessage = 'Đang chờ chuyển khoản';
  List<Map<String, dynamic>> history = [];
  String? historyError;
  bool historyLoading = true;
  int _historyRun = 0;
  final _userId = Api.instance.user?.id;
  final _token = Api.instance.token;
  bool get _sameAccount => Api.instance.user?.id == _userId &&
      Api.instance.token == _token;

  void _updateBalance(dynamic value) {
    final next = int.tryParse('$value');
    if (next == null) return;
    balance = next;
    final user = Api.instance.user;
    if (user != null) {
      Api.instance.user = User(user.id, user.email, user.name, next, user.role);
    }
  }

  int _number(dynamic value, [int fallback = 0]) =>
      value is num ? value.toInt() : int.tryParse('$value') ?? fallback;
  Map<String, dynamic>? success;
  Timer? _t;
  @override
  void initState() {
    super.initState();
    _create();
    _loadHistory();
  }

  @override
  void dispose() {
    _t?.cancel();
    super.dispose();
  }

  Future<void> _create() async {
    setState(() { creating = true; error = null; success = null; });
    final (c, j, _) = await Api.instance.rawPost('/api/site/deposit/bank/create', {});
    if (!mounted) return;
    if (!_sameAccount) {
      _t?.cancel();
      Navigator.pop(context);
      return;
    }
    if (c < 200 || c >= 300 || j == null) {
      setState(() { creating = false; error = '${j?['error'] ?? 'Không tạo được mã nạp tiền (mã $c)'}'; });
      return;
    }
    final cursor = int.tryParse('${j['sinceId']}');
    if (j['permanent'] != true || cursor == null || cursor < 0 || '${j['transferCode'] ?? ''}'.trim().isEmpty) {
      setState(() { creating = false; error = 'Máy chủ chưa hỗ trợ mã nạp cố định'; });
      return;
    }
    setState(() {
      creating = false;
      data = j;
      sinceId = cursor;
      _updateBalance(j['balance']);
    });
    _startTimer();
  }

  void _startTimer() {
    _t?.cancel();
    _t = Timer.periodic(const Duration(seconds: 5), (_) => _check());
  }

  Future<void> _check() async {
    if (!mounted || checking || data == null || success != null) return;
    setState(() => checking = true);
    final (c, j, _) = await Api.instance.rawPost('/api/site/deposit/bank/check', {'sinceId': sinceId});
    if (!mounted) return;
    if (!_sameAccount) {
      _t?.cancel();
      Navigator.pop(context);
      return;
    }
    if (c < 200 || c >= 300 || j == null) {
      setState(() { checking = false; checkMessage = '${j?['error'] ?? 'Không kiểm tra được giao dịch'}'; });
      return;
    }
    final nextId = _number(j['sinceId'] ?? j['depositId']);
    final received = j['success'] == true && nextId > sinceId;
    setState(() {
      checking = false;
      _updateBalance(j['balance']);
      checkMessage = '${j['message'] ?? 'Đang chờ chuyển khoản'}';
      if (received) { sinceId = nextId; success = j; }
    });
    if (received) {
      widget.onPaid();
      _loadHistory();
    }
  }

  Future<void> _loadHistory() async {
    final run = ++_historyRun;
    setState(() => historyLoading = true);
    final (c, j, _) = await Api.instance.rawGet('/api/site/deposit/bank/history');
    if (!mounted || run != _historyRun || !_sameAccount) return;
    setState(() {
      historyLoading = false;
      if (c >= 200 && c < 300 && j != null) {
        history = ((j['deposits'] as List?) ?? []).whereType<Map<String, dynamic>>().toList();
        historyError = null;
      } else {
        historyError = '${j?['error'] ?? 'Không tải được lịch sử nạp tiền'}';
      }
    });
  }

  String _date(dynamic value) {
    final n = _number(value);
    if (n <= 0) return '—';
    final d = DateTime.fromMillisecondsSinceEpoch(n < 100000000000 ? n * 1000 : n);
    String pad(int n) => n.toString().padLeft(2, '0');
    return '${pad(d.hour)}:${pad(d.minute)} ${pad(d.day)}/${pad(d.month)}/${d.year}';

  }

  Future<void> _copy(String label, String v) async {
    await Clipboard.setData(ClipboardData(text: v));
    if (!mounted) return;
    setState(() => copied = label);
    Future.delayed(const Duration(milliseconds: 1500), () { if (mounted && copied == label) setState(() => copied = null); });
  }

  Widget _row(String label, String v, {bool canCopy = false, bool strong = false}) => Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Row(children: [
          SizedBox(width: 100, child: Text(label, style: TextStyle(fontSize: 12, color: Jp.muted))),
          Flexible(child: Text(v.isEmpty ? '—' : v, style: TextStyle(fontSize: 13, fontWeight: strong ? FontWeight.w900 : FontWeight.w600, color: strong ? Jp.primary : Jp.text))),
          if (canCopy && v.isNotEmpty)
            InkWell(
              onTap: () => _copy(label, v),
              child: Padding(padding: const EdgeInsets.only(left: 8), child: JpIcon(copied == label ? JpIcons.check : JpIcons.copy, size: 16, color: copied == label ? Jp.success : Jp.primary)),
            ),
        ]),
      );

  @override
  Widget build(BuildContext context) {
    final d = data;
    final bank = (d?['bank'] as Map?)?.cast<String, dynamic>() ?? {};
    final qrUrl = '${bank['qrUrl'] ?? ''}';

    final promo = bank['promo'];
    return Stack(children: [
      Column(children: [
        Padding(
          padding: const EdgeInsets.only(top: 10, bottom: 4),
          child: Container(width: 40, height: 4, decoration: BoxDecoration(color: Jp.lineStrong, borderRadius: BorderRadius.circular(2))),
        ),
        Expanded(
          child: ListView(padding: const EdgeInsets.fromLTRB(16, 4, 16, 24), children: [
            const Text('VÍ J2ME PLAY', style: TextStyle(color: Jp.primary, fontSize: 11, fontWeight: FontWeight.w700, letterSpacing: 1)),
            Text('Nạp tiền', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w900, color: Jp.text)),
            Text('Chuyển đúng nội dung, hệ thống tự cộng số dư.', style: TextStyle(fontSize: 12, color: Jp.muted)),
            const SizedBox(height: 12),
            if (creating && d == null) const Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator(color: Jp.primary)))
            else if (error != null) ...[Text(error!, style: const TextStyle(color: Jp.danger, fontSize: 13)), PrimaryButton('Thử lại', _create)]
            else if (d != null) ...[
              Container(
                padding: const EdgeInsets.all(14),
                decoration: BoxDecoration(border: Border.all(color: Jp.line), borderRadius: BorderRadius.circular(14)),
                child: Column(children: [
                  const Text('ATM TỰ ĐỘNG · VietQR', style: TextStyle(fontSize: 11, fontWeight: FontWeight.w700, color: Jp.primary, letterSpacing: 0.8)),
                  const SizedBox(height: 10),
                  Container(
                    width: 220,
                    height: 220,
                    padding: const EdgeInsets.all(8),
                    decoration: BoxDecoration(color: Colors.white, border: Border.all(color: Jp.line), borderRadius: BorderRadius.circular(10)),
                    child: qrUrl.isEmpty
                        ? Center(child: Text('Không tải được QR', style: TextStyle(fontSize: 12, color: Jp.muted)))
                        : Image.network(qrUrl, fit: BoxFit.contain, errorBuilder: (_, __, ___) => Center(child: Text('Không tải được QR', style: TextStyle(fontSize: 12, color: Jp.muted)))),
                  ),
                  const SizedBox(height: 8),
                  Text(checkMessage, textAlign: TextAlign.center, style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Jp.infoBlue)),
                  TextButton(onPressed: checking ? null : _check, child: Text(checking ? 'Đang kiểm tra…' : 'Kiểm tra giao dịch')),
                ]),
              ),
              const SizedBox(height: 10),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                decoration: BoxDecoration(color: Jp.bgFaint, borderRadius: BorderRadius.circular(12)),
                child: Column(children: [
                  _row('Số dư', money(balance), strong: true),
                  _row('Ngân hàng', '${bank['bankName'] ?? ''}'),
                  _row('Số tài khoản', '${bank['accountNumber'] ?? ''}', canCopy: true),
                  _row('Chủ tài khoản', '${bank['accountName'] ?? ''}'),
                  _row('Nội dung', '${d['transferCode'] ?? ''}', canCopy: true, strong: true),
                  _row('Nạp tối thiểu', money(((bank['minDeposit'] ?? 0) as num).toInt())),
                ]),
              ),
              const SizedBox(height: 10),
              Container(
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(color: const Color(0xFFFFF8E6), border: Border.all(color: const Color(0xFFFBE3A6)), borderRadius: BorderRadius.circular(12)),
                child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                  const Text('Ghi chú', style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: Color(0xFF8A5A00))),
                  if (promo is Map) Padding(padding: const EdgeInsets.only(top: 4), child: Text('🎁 Khuyến mãi: ${promo['percent'] ?? 0}% · từ ${money(_number(promo['min']))}${_number(promo['max']) > 0 ? ' đến ${money(_number(promo['max']))}' : ''}', style: const TextStyle(fontSize: 12, color: Jp.success, fontWeight: FontWeight.w600))),
                  if ('${bank['notice'] ?? ''}'.isNotEmpty) Padding(padding: const EdgeInsets.only(top: 4), child: Text('${bank['notice']}', style: const TextStyle(fontSize: 12, color: Color(0xFF6B4E16)))),
                  const Padding(padding: EdgeInsets.only(top: 4), child: Text('• Chuyển đúng số tài khoản và nội dung, giao dịch hợp lệ được cộng vào ví tự động.', style: TextStyle(fontSize: 12, color: Color(0xFF6B4E16)))),
                  const Padding(padding: EdgeInsets.only(top: 2), child: Text('• Mã nạp cố định, dùng lại cho mọi lần chuyển khoản.', style: TextStyle(fontSize: 12, color: Color(0xFF6B4E16)))),
                ]),
              ),
            ],
            const SizedBox(height: 16),
            Text('Lịch sử nạp tiền', style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700, color: Jp.text)),
            if (historyLoading && history.isEmpty) const Center(child: CircularProgressIndicator())
            else if (historyError != null) TextButton(onPressed: _loadHistory, child: Text('$historyError · Thử lại'))
            else if (history.isEmpty) Text('Chưa có giao dịch', style: TextStyle(color: Jp.muted, fontSize: 13))
            else for (final entry in history)
              Container(
                margin: const EdgeInsets.only(top: 8),
                padding: const EdgeInsets.all(12),
                decoration: cardDeco(radius: 10),
                child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                  _row('Số tiền', money(_number(entry['amount']))),
                  if (_number(entry['promoAmount']) > 0) _row('Khuyến mãi', money(_number(entry['promoAmount']))),
                  _row('Tổng cộng', money(_number(entry['totalAmount'] ?? entry['amount'])), strong: true),
                  _row('Trạng thái', entry['status'] == 'success' ? 'Thành công' : '${entry['message'] ?? entry['status'] ?? ''}'),
                  _row('Thời gian', _date(_number(entry['paidAt']) > 0 ? entry['paidAt'] : entry['createdAt'])),
                ]),
              ),
          ]),
        ),
      ]),
      if (success != null)
        Positioned.fill(
          child: Container(
            color: const Color(0x8017172F),
            alignment: Alignment.center,
            child: Container(
              margin: const EdgeInsets.all(28),
              padding: const EdgeInsets.all(20),
              decoration: BoxDecoration(color: Jp.surface, borderRadius: BorderRadius.circular(20), border: Border.all(color: Jp.lineStrong)),
              child: Column(mainAxisSize: MainAxisSize.min, children: [
                Container(width: 56, height: 56, decoration: const BoxDecoration(color: Jp.success, shape: BoxShape.circle), child: const JpIcon(JpIcons.check, color: Colors.white, size: 30)),
                const SizedBox(height: 12),
                Text('Nạp tiền thành công', style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: Jp.text)),
                Text('+${money((((success!['totalAmount'] ?? success!['amount']) ?? 0) as num).toInt())}', style: const TextStyle(fontSize: 26, fontWeight: FontWeight.w900, color: Jp.success)),
                const SizedBox(height: 8),
                _row('Số dư mới', money(((success!['balance'] ?? 0) as num).toInt()), strong: true),
                const SizedBox(height: 10),
                PrimaryButton('Tiếp tục', () => setState(() => success = null), height: 40, fontSize: 14),
              ]),
            ),
          ),
        ),
    ]);
  }
}
