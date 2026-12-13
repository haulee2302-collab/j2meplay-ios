import 'dart:convert';
import 'dart:io';

import 'package:socks5_proxy/socks_client.dart';

import 'proxy.dart';

/// Connectivity check for the proxy configuration screen.
Future<String> testProxy(LocalProxy proxy) async {
  const timeout = Duration(seconds: 20);
  final elapsed = Stopwatch()..start();
  final client = HttpClient()..connectionTimeout = timeout;
  try {
    if (proxy.type == 'socks5') {
      final addresses = await InternetAddress.lookup(proxy.host).timeout(timeout);
      SocksTCPClient.assignToHttpClient(client, [
        ProxySettings(addresses.first, proxy.port,
          username: proxy.user.isEmpty ? null : proxy.user,
          password: proxy.user.isEmpty ? null : proxy.pass),
      ]);
    } else if (proxy.type == 'http') {
      client.findProxy = (_) => 'PROXY ${proxy.host}:${proxy.port}';
      if (proxy.user.isNotEmpty) {
        client.addProxyCredentials(proxy.host, proxy.port, '', HttpClientBasicCredentials(proxy.user, proxy.pass));
      }
    } else {
      throw const SocketException('Loại proxy không được hỗ trợ');
    }
    final request = await client.getUrl(Uri.https('api.ipify.org')).timeout(timeout);
    final response = await request.close().timeout(timeout);
    if (response.statusCode != HttpStatus.ok) {
      throw HttpException('Máy chủ kiểm tra trả về ${response.statusCode}');
    }
    final ip = (await response.transform(utf8.decoder).join().timeout(timeout)).trim();
    return 'Proxy hoạt động (${elapsed.elapsedMilliseconds} ms). IP ra ngoài: $ip';
  } finally {
    client.close(force: true);
  }
}
