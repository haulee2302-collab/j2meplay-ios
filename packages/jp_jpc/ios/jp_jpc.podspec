Pod::Spec.new do |s|
  s.name = 'jp_jpc'
  s.version = '0.0.1'
  s.summary = 'Metal renderer for JPC1'
  s.homepage = 'https://github.com/haulee2302-collab/j2meplay-ios'
  s.license = { :type => 'MIT' }
  s.author = { 'J2ME Play' => 'noreply@example.com' }
  s.source = { :path => '.' }
  s.source_files = 'Classes/**/*.{swift,h,m}'
  s.public_header_files = 'Classes/**/*.h'
  s.libraries = 'z'
  s.dependency 'Flutter'
  s.dependency 'jp_pip'
  s.frameworks = 'Metal', 'CoreVideo', 'CoreText', 'CoreGraphics', 'UIKit'
  s.platform = :ios, '12.0'
  if File.file?(File.join(__dir__, 'MiniJvm/libj2meplay_minijvm.a'))
    s.source_files = 'Classes/**/*.{swift,h,m}', 'MiniJvm/IosSession.h'
    s.public_header_files = 'Classes/**/*.h', 'MiniJvm/IosSession.h'
    s.vendored_libraries = 'MiniJvm/*.a'
    s.resource_bundles = { 'jp_minijvm' => ['MiniJvm/resources/*'] }
    s.frameworks = 'Metal', 'CoreVideo', 'CoreText', 'CoreGraphics', 'UIKit', 'ImageIO', 'CoreHaptics', 'AVFoundation'
    s.pod_target_xcconfig = { 'SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '$(inherited) JP_MINIJVM' }
  end
  s.swift_version = '5.0'
end
