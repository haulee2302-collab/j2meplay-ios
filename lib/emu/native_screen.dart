import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../theme.dart';
import 'session.dart';

Map<String, Object?> _map(Object? value) => (value as Map).cast<String, Object?>();
List<Map<String, Object?>> _entries(Object? value) =>
    [for (final entry in value as List? ?? const []) _map(entry)];

class NativeMidpScreenView extends StatefulWidget {
  final EmuSession session;
  final Map<String, Object?> screen;

  const NativeMidpScreenView({super.key, required this.session, required this.screen});

  @override
  State<NativeMidpScreenView> createState() => NativeMidpScreenViewState();
}

class NativeMidpScreenViewState extends State<NativeMidpScreenView> {
  final Map<int, TextEditingController> _text = {};
  final Map<int, FocusNode> _focus = {};
  final Map<int, Map<String, Object?>> _fields = {};
  final Map<int, Set<int>> _selected = {};
  final Map<int, int> _gauge = {};
  int? _listCursor;

  @override
  void initState() {
    super.initState();
    widget.session.nativeScreenKeyTargets.add(_key);
  }

  @override
  void didUpdateWidget(covariant NativeMidpScreenView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.session != widget.session) {
      oldWidget.session.nativeScreenKeyTargets.remove(_key);
      widget.session.nativeScreenKeyTargets.add(_key);
    }
  }

  void _key(String? key, String phase, String? text) {
    if (phase == 'up') return;
    if (text != null) {
      editFromKeypad(text);
    } else if (key == 'BACKSPACE') {
      editFromKeypad(null);
    } else if (key != null && key.length == 1 && '0123456789'.contains(key)) {
      editFromKeypad(key);
    } else if (key != null) {
      activateKey(key);
    }
  }

  Map<String, Object?> get screen => widget.screen;
  bool get isTextBox => screen['kind'] == 'textbox';

  void _send(String kind, int index, [String value = '']) =>
      widget.session.nativeScreenInput(screen['id'] as int, kind, index, value);

  TextInputType _keyboard(int kind) => switch (kind) {
    1 => TextInputType.emailAddress,
    2 => const TextInputType.numberWithOptions(signed: true),
    3 => TextInputType.phone,
    4 => TextInputType.url,
    5 => const TextInputType.numberWithOptions(decimal: true, signed: true),
    _ => isTextBox ? TextInputType.multiline : TextInputType.text,
  };

  List<TextInputFormatter> _formatters(Map<String, Object?> field) {
    final kind = (field['constraints'] as int) & 0xffff;
    return [
      if (kind == 2) FilteringTextInputFormatter.allow(RegExp(r'[0-9-]')),
      if (kind == 3) FilteringTextInputFormatter.allow(RegExp(r'[0-9+*#(), -]')),
      if (kind == 5) FilteringTextInputFormatter.allow(RegExp(r'[0-9.,-]')),
      if ((field['max'] as int) > 0) LengthLimitingTextInputFormatter(field['max'] as int),
    ];
  }

  int? _activeField({bool defaultField = false}) {
    for (final entry in _focus.entries) {
      if (entry.value.hasFocus) return entry.key;
    }
    if ((isTextBox || defaultField) && _fields.isNotEmpty) return _fields.keys.first;
    return null;
  }

  bool focusText() {
    final index = _activeField(defaultField: true);
    if (index == null || ((_fields[index]!['constraints'] as int) & 0x20000) != 0) return false;
    final focus = _focus[index];
    if (focus == null) return false;
    if (focus.hasFocus) {
      focus.unfocus();
      return true;
    }
    focus.requestFocus();
    SystemChannels.textInput.invokeMethod<void>('TextInput.show');
    return true;
  }

  bool editFromKeypad(String? text) {
    final index = _activeField();
    if (index == null) return false;
    final field = _fields[index]!;
    if (((field['constraints'] as int) & 0x20000) != 0) return true;
    final controller = _text[index]!;
    final old = controller.value;
    var start = old.selection.isValid ? old.selection.start : old.text.length;
    final end = old.selection.isValid ? old.selection.end : old.text.length;
    if (text == null && start == end && start > 0) {
      start -= old.text.substring(0, start).characters.last.length;
    }
    var value = TextEditingValue(
      text: old.text.replaceRange(start, end, text ?? ''),
      selection: TextSelection.collapsed(offset: start + (text?.length ?? 0)),
    );
    for (final formatter in _formatters(field)) {
      value = formatter.formatEditUpdate(old, value);
    }
    controller.value = value;
    _send('text', index, value.text);
    return true;
  }

  bool activateKey(String key) {
    if (screen['kind'] == 'list') {
      final options = _entries(screen['options']);
      if (options.isNotEmpty) {
        final selected = options.indexWhere((entry) => entry['selected'] == true);
        final current = _listCursor ?? (selected < 0 ? 0 : selected);
        if (key == 'UP' || key == 'DOWN') {
          setState(() => _listCursor = (current + (key == 'UP' ? -1 : 1)).clamp(0, options.length - 1));
          return true;
        }
        if (key == 'OK' && screen['type'] == 3) {
          _send('select', current, '1');
          return true;
        }
      }
    }
    final commands = _entries(screen['commands']);
    final back = commands.indexWhere((cmd) => const [2, 3, 6, 7].contains(cmd['type']));
    final primary = commands.indexWhere((cmd) => const [1, 4, 5, 8].contains(cmd['type']));
    final index = switch (key) {
      'SOFT1' || 'OK' => primary,
      'SOFT2' || 'BACK' => back,
      _ => -1,
    };
    if (index >= 0) {
      _send('command', index);
      return true;
    }
    if (commands.isEmpty && screen['kind'] == 'alert' && const ['SOFT1', 'OK', 'BACK', 'SOFT2'].contains(key)) {
      _send('command', -1);
      return true;
    }
    return false;
  }

  Widget _field(int index, Map<String, Object?> field) {
    _fields[index] = field;
    final controller = _text.putIfAbsent(index, () => TextEditingController(text: field['text'] as String));
    final constraints = field['constraints'] as int;
    final password = (constraints & 0x10000) != 0;
    return TextField(
      controller: controller,
      focusNode: _focus.putIfAbsent(index, FocusNode.new),
      readOnly: (constraints & 0x20000) != 0,
      obscureText: password,
      autocorrect: !password && (constraints & 0x80000) == 0,
      enableSuggestions: !password && (constraints & 0x80000) == 0,
      maxLines: isTextBox && !password ? 4 : 1,
      keyboardType: _keyboard(constraints & 0xffff),
      inputFormatters: _formatters(field),
      decoration: const InputDecoration(isDense: true, border: OutlineInputBorder()),
      onChanged: (value) => _send('text', index, value),
    );
  }

  Widget _options(int owner, Map<String, Object?> group) {
    final type = group['type'] as int;
    final options = _entries(group['options']);
    final selected = _selected.putIfAbsent(owner, () => {
      for (var i = 0; i < options.length; i++) if (options[i]['selected'] == true) i,
    });
    return Column(
      children: [
        for (var i = 0; i < options.length; i++)
          ListTile(
            dense: true,
            contentPadding: const EdgeInsets.symmetric(horizontal: 4),
            title: Text(options[i]['text'] as String),
            selected: owner == -1 && _listCursor == i,
            trailing: type == 3 ? null : Icon(
              type == 2
                  ? (selected.contains(i) ? Icons.check_box : Icons.check_box_outline_blank)
                  : (selected.contains(i) ? Icons.radio_button_checked : Icons.radio_button_off),
              size: 18,
            ),
            onTap: () {
              final on = type != 2 || !selected.contains(i);
              setState(() {
                if (owner == -1) _listCursor = i;
                if (type != 2) selected.clear();
                if (on) { selected.add(i); } else { selected.remove(i); }
              });
              if (owner == -1) {
                _send('select', i, on ? '1' : '0');
              } else {
                _send('choice', owner, '${on ? i + 1 : -i - 1}');
              }
            },
          ),
      ],
    );
  }

  Widget _value(int index, Map<String, Object?> value) {
    switch (value['kind']) {
      case 'field':
        return _field(index, value);
      case 'choice':
        return _options(index, value);
      case 'gauge':
        final max = value['max'] as int;
        final current = _gauge[index] ?? value['value'] as int;
        if (max <= 0) return const LinearProgressIndicator();
        if (value['interactive'] != true) {
          return LinearProgressIndicator(value: current.clamp(0, max) / max);
        }
        return Slider(
          max: max.toDouble(),
          value: current.clamp(0, max).toDouble(),
          onChanged: (next) => setState(() => _gauge[index] = next.round()),
          onChangeEnd: (next) => _send('gauge', index, '${next.round()}'),
        );
      default:
        return Text(value['text'] as String? ?? '');
    }
  }

  Widget _formItem(int index, Map<String, Object?> item) => Padding(
    padding: const EdgeInsets.only(bottom: 12),
    child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      if ((item['label'] as String).isNotEmpty)
        Padding(padding: const EdgeInsets.only(bottom: 4), child: Text(item['label'] as String)),
      _value(index, _map(item['value'])),
      for (final (command, entry) in _entries(item['commands']).indexed)
        TextButton(
          onPressed: () => _send('itemCommand', index, '$command'),
          child: Text(entry['label'] as String),
        ),
    ]),
  );

  @override
  void dispose() {
    widget.session.nativeScreenKeyTargets.remove(_key);
    for (final controller in _text.values) { controller.dispose(); }
    for (final focus in _focus.values) { focus.dispose(); }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final commands = _entries(screen['commands']);
    final items = _entries(screen['items']);
    final commandOrder = List<int>.generate(commands.length, (index) => index)
      ..sort((a, b) => (commands[a]['priority'] as int).compareTo(commands[b]['priority'] as int));
    return Material(
      color: Jp.surface,
      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        if ((screen['title'] as String).isNotEmpty)
          Container(
            color: Jp.primary,
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
            child: Text(screen['title'] as String, style: const TextStyle(color: Colors.white)),
          ),
        Expanded(
          child: ListView(padding: const EdgeInsets.all(10), children: [
            if (isTextBox && items.isNotEmpty) _field(0, items.first)
            else if (screen['kind'] == 'list') _options(-1, screen)
            else if (screen['kind'] == 'alert') Text(screen['text'] as String)
            else for (final (index, item) in items.indexed) _formItem(index, item),
          ]),
        ),
        if (commands.isNotEmpty || screen['kind'] == 'alert')
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(children: [
              for (final index in commandOrder)
                TextButton(onPressed: () => _send('command', index), child: Text(commands[index]['label'] as String)),
              if (commands.isEmpty)
                TextButton(onPressed: () => _send('command', -1), child: const Text('OK')),
            ]),
          ),
      ]),
    );
  }
}
