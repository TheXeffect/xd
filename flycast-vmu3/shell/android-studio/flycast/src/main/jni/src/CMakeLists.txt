target_include_directories(${PROJECT_NAME} PRIVATE ./)
target_sources(${PROJECT_NAME} PRIVATE
			android_gamepad.h
			android_input.cpp
			android_keyboard.h
			android_locale.h
			android_storage.h
			Android.cpp
			http_client.h
			i18n.cpp
			jni_util.h
			swappygl.cpp
			swappyvk.cpp
			vmu_emu_jni.cpp
			vmu_link.cpp)

# XD VMU-3: vendored libevmu (playable VMU emulator core, MIT, pinned at
# d6f31e4ebc8cb897369e2626f23f65d568dcf874 — see ../libevmu). Built as a
# static library and linked into libflycast.so; driven from
# vmu_emu_jni.cpp. EVMU_RESULT_ERROR_ASSERT must be OFF: with it ON,
# libevmu aborts the process on API errors instead of returning them.
set(EVMU_RESULT_ERROR_ASSERT OFF CACHE BOOL "libevmu: return API errors, do not abort" FORCE)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../libevmu ${CMAKE_CURRENT_BINARY_DIR}/libevmu)
target_link_libraries(${PROJECT_NAME} PRIVATE libLibElysianVMU)

# XD uses the debug variant on Thor. Optimize the CPU interpreter there too.
target_compile_options(libLibElysianVMU PRIVATE "$<$<CONFIG:Debug>:-O2>")
target_compile_definitions(${PROJECT_NAME} PRIVATE XD_VMU_GUARD=1)
