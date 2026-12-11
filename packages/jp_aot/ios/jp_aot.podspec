Pod::Spec.new do |s|
  s.name = 'jp_aot'
  s.version = '0.0.1'
  s.summary = 'Java AOT guest runtime for J2ME Play'
  s.homepage = 'https://github.com/haulee2302-collab/j2meplay-ios'
  s.license = { :type => 'MIT' }
  s.author = { 'J2ME Play' => 'noreply@example.com' }
  s.source = { :path => '.' }
  s.source_files = 'Classes/*.{h,m}'
  s.public_header_files = 'Classes/*.h'
  s.dependency 'Flutter'
  s.platform = :ios, '12.0'
  s.frameworks = 'CoreVideo', 'Foundation', 'UIKit'
  s.requires_arc = true
  s.vendored_frameworks = 'Frameworks/JpAot.framework'
end
