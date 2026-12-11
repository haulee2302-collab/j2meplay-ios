import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../jvm/midp.dart';
import '../jvm/vm.dart';
import '../theme.dart';

/// Hiển thị màn hình MIDP không phải Canvas: TextBox, Form, List, Alert, kèm các nút lệnh.
class MidpScreenView extends StatefulWidget {
  final Midp midp;
  const MidpScreenView({super.key, required this.midp});
  @override
  State<MidpScreenView> createState() => MidpScreenViewState();
}

class MidpScreenViewState extends State<MidpScreenView> {
  Midp get m => widget.midp;
  JObject get o => m.form!;
  String str(dynamic x) => x == null ? '' : ((x as JObject).native as String? ?? '');
  JObject? _renderedForm;
  final Map<JObject, TextEditingController> _ctl = {};
  final Map<JObject, FocusNode> _focus = {};

  bool editFromKeypad(String? text) {
    final form = m.form;
    if (form == null) return false;
    JObject? field = form.cls.name.endsWith('/TextBox') ? form : null;
    for (final entry in identical(form, _renderedForm) ? _focus.entries : const <MapEntry<JObject, FocusNode>>[]) {
      if (entry.value.hasFocus) {
        field = entry.key;
        break;
      }
    }
    if (field == null) return false;
    final constraints = (field.f['\$cons'] ?? 0) as int;
    if ((constraints & 0x20000) != 0) return true;
    final controller = _c(field);
    final old = controller.value;
    final selection = old.selection;
    var start = selection.isValid ? selection.start : old.text.length;
    final end = selection.isValid ? selection.end : old.text.length;
    if (text == null && start == end && start > 0) {
      start -= old.text.substring(0, start).characters.last.length;
    }
    var value = TextEditingValue(
      text: old.text.replaceRange(start, end, text ?? ''),
      selection: TextSelection.collapsed(offset: start + (text?.length ?? 0)),
    );
    if ((constraints & 0xffff) == 2) {
      value = FilteringTextInputFormatter.allow(RegExp(r'[0-9-]')).formatEditUpdate(old, value);
    }
    final max = (field.f['\$max'] ?? 0) as int;
    if (max > 0) {
      value = LengthLimitingTextInputFormatter(max).formatEditUpdate(old, value);
    }
    controller.value = value;
    field.f['\$text'] = m.vm.str(value.text);
    return true;
  }

  TextEditingController _c(JObject owner) => _ctl.putIfAbsent(owner, () => TextEditingController(text: str(owner.f['\$text'])));

  Widget _field(JObject owner, {int lines = 1}) {
    final cons = (owner.f['\$cons'] ?? 0) as int;
    final max = (owner.f['\$max'] ?? 0) as int;
    final kind = cons & 0xFFFF;
    final password = (cons & 0x10000) != 0;
    return TextField(
      controller: _c(owner),
      focusNode: _focus.putIfAbsent(owner, FocusNode.new),
      readOnly: (cons & 0x20000) != 0,
      maxLength: max > 0 ? max : null,
      maxLines: password ? 1 : lines,
      obscureText: password,
      keyboardType: kind == 2 || kind == 3 ? TextInputType.number : (kind == 1 ? TextInputType.emailAddress : (kind == 4 ? TextInputType.url : TextInputType.text)),
      inputFormatters: kind == 2 ? [FilteringTextInputFormatter.allow(RegExp(r'[0-9\-]'))] : null,
      decoration: InputDecoration(isDense: true, border: const OutlineInputBorder(), counterText: ''),
      onChanged: (v) => owner.f['\$text'] = m.vm.str(v),
    );
  }

  Widget _body() {
    final name = o.cls.name.split('/').last;
    switch (name) {
      case 'TextBox':
        return Padding(padding: const EdgeInsets.all(14), child: _field(o, lines: 6));
      case 'Alert':
        return Padding(padding: const EdgeInsets.all(20), child: Center(child: Text(str(o.f['\$text']), textAlign: TextAlign.center, style: TextStyle(fontSize: 14, color: Jp.text))));
      case 'List':
        final els = (o.f['\$els'] as List?) ?? const [];
        final type = (o.f['\$ltype'] ?? 3) as int;
        return ListView.separated(
          itemCount: els.length,
          separatorBuilder: (_, __) => Divider(height: 1, color: Jp.line),
          itemBuilder: (_, i) => ListTile(
            dense: true,
            title: Text(str(els[i]), style: TextStyle(fontSize: 14, color: Jp.text)),
            trailing: type == 3 ? null : Icon(((o.f['\$sel'] ?? 0) == i) ? Icons.radio_button_checked : Icons.radio_button_off, size: 18, color: Jp.primary),
            onTap: () { m.selectListItem(i); setState(() {}); },
          ),
        );
      default:
        final items = (o.f['\$items'] as List?) ?? const [];
        return ListView(padding: const EdgeInsets.all(12), children: [
          for (final it in items)
            Padding(
              padding: const EdgeInsets.only(bottom: 10),
              child: _item(it as JObject),
            ),
        ]);
    }
  }

  Widget _item(JObject it) {
    final n = it.cls.name.split('/').last;
    final label = str(it.f['\$label']);
    final head = label.isEmpty ? const SizedBox.shrink() : Padding(padding: const EdgeInsets.only(bottom: 4), child: Text(label, style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Jp.text)));
    if (n == 'TextField') return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [head, _field(it)]);
    if (n == 'ChoiceGroup') {
      final els = (it.f['\$els'] as List?) ?? const [];
      return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        head,
        for (var i = 0; i < els.length; i++)
          InkWell(
            onTap: () => setState(() => it.f['\$sel'] = i),
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 6),
              child: Row(children: [
                Icon((it.f['\$sel'] ?? 0) == i ? Icons.radio_button_checked : Icons.radio_button_off, size: 18, color: Jp.primary),
                const SizedBox(width: 8),
                Expanded(child: Text(str(els[i]), style: TextStyle(fontSize: 13, color: Jp.text))),
              ]),
            ),
          ),
      ]);
    }
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [head, Text(str(it.f['\$text']), style: TextStyle(fontSize: 13, color: Jp.text))]);
  }

  /// Thanh phím mềm như điện thoại J2ME: phím phải = Back/Cancel/Exit/Stop, phím trái = lệnh còn lại (nhiều lệnh thì thành "Menu").
  Widget _softBar(List<JObject> cmds, bool isAlert) {
    int type(JObject c) => (c.f['\$t'] ?? 1) as int;
    JObject? right;
    for (final c in cmds) {
      if (const [2, 3, 6, 7].contains(type(c))) {
        right = c;
        break;
      }
    }
    final rest = [for (final c in cmds) if (c != right) c];
    Widget key(String text, VoidCallback f, Alignment al) => Expanded(
          child: InkWell(
            onTap: f,
            child: Container(
              height: 42,
              alignment: al,
              padding: const EdgeInsets.symmetric(horizontal: 14),
              child: Text(text, maxLines: 1, overflow: TextOverflow.ellipsis, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: Jp.primary)),
            ),
          ),
        );
    Widget left = const Expanded(child: SizedBox());
    if (rest.length == 1) {
      final c = rest.first;
      left = key(str(c.f['\$l']), () => m.fireCommand(c), Alignment.centerLeft);
    } else if (rest.length > 1) {
      left = key('Menu', () => _menu(rest), Alignment.centerLeft);
    } else if (cmds.isEmpty && isAlert) {
      left = key('OK', m.dismissAlert, Alignment.centerLeft);
    }
    return Container(
      decoration: BoxDecoration(color: Jp.surface, border: Border(top: BorderSide(color: Jp.line))),
      child: Row(children: [
        left,
        if (right != null) key(str(right.f['\$l']), () => m.fireCommand(right!), Alignment.centerRight) else const Expanded(child: SizedBox()),
      ]),
    );
  }

  List<JObject>? _menuList;

  void _menu(List<JObject> list) => setState(() => _menuList = list);

  @override
  Widget build(BuildContext context) {
    if (m.form == null) return const SizedBox.shrink();
    if (!identical(_renderedForm, o)) {
      _renderedForm = o;
      _menuList = null;
      for (final c in _ctl.values) {
        c.dispose();
      }
      _ctl.clear();
      for (final node in _focus.values) {
        node.dispose();
      }
      _focus.clear();
    }
    final cmds = [for (final c in ((o.f['\$cmds'] as List?) ?? const [])) c as JObject];
    cmds.sort((a, b) => ((a.f['\$p'] ?? 0) as int).compareTo((b.f['\$p'] ?? 0) as int));
    final isAlert = o.cls.name.endsWith('Alert');
    final page = Material(
      color: Jp.surface,
      child: Column(children: [
        Container(
          width: double.infinity,
          color: Jp.primary,
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
          child: Text(str(o.f['\$title']).isEmpty ? 'Game' : str(o.f['\$title']), maxLines: 1, overflow: TextOverflow.ellipsis, style: const TextStyle(color: Colors.white, fontSize: 13, fontWeight: FontWeight.w700)),
        ),
        Expanded(child: _body()),
        _softBar(cmds, isAlert),
      ]),
    );
    final ml = _menuList;
    if (ml == null) return page;
    return Stack(children: [
      page,
      Positioned.fill(child: GestureDetector(behavior: HitTestBehavior.opaque, onTap: () => setState(() => _menuList = null), child: Container(color: const Color(0x66000000)))),
      Positioned(
        left: 6, right: 6, bottom: 6,
        child: Material(
          color: Jp.surface,
          borderRadius: BorderRadius.circular(10),
          elevation: 4,
          clipBehavior: Clip.antiAlias,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxHeight: 260),
            child: ListView(shrinkWrap: true, padding: EdgeInsets.zero, children: [
              for (final cmd in ml)
                InkWell(
                  onTap: () {
                    setState(() => _menuList = null);
                    m.fireCommand(cmd);
                  },
                  child: Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 11),
                    child: Text(str(cmd.f['\$l']), maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: Jp.text)),
                  ),
                ),
            ]),
          ),
        ),
      ),
    ]);
  }

  @override
  void dispose() {
    for (final c in _ctl.values) {
      c.dispose();
    }
    for (final node in _focus.values) {
      node.dispose();
    }
    super.dispose();
  }
}
