# 固定版の mtmd はスレッド数を毎回読むが、変更する公開 API がない。
# mtmd.cpp を直接コンパイルする代わりに、同じ実装に設定関数だけ加えたファイルを使う。
get_target_property(mtmd_dir mtmd SOURCE_DIR)
set_source_files_properties("${mtmd_dir}/mtmd.cpp" TARGET_DIRECTORY mtmd PROPERTIES HEADER_FILE_ONLY ON)
target_sources(mtmd PRIVATE "${CMAKE_CURRENT_LIST_DIR}/mtmd_threads.cpp")
