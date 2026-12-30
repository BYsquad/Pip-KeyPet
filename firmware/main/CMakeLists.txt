file(GLOB THEME_FONTS ${CMAKE_CURRENT_LIST_DIR}/../../ui/fonts/font_*_*.c)
idf_component_register(SRCS main.c ble.c debug.c android_link.c fast_ota.c journal.c ../../ui/face.c ../../ui/imu.c ../../ui/pip.c ../../ui/doodle.c ../../ui/pet.c ../../ui/shell.c ../../ui/apps.c ../../ui/voice.c ../../ui/profile.c
                            ../../ui/theme.c ../../ui/phone.c ../../ui/mic.c ../../ui/maze.c ${THEME_FONTS}
                       INCLUDE_DIRS ../../ui
                       PRIV_REQUIRES app_update bt mbedtls esp_delta_ota esp_app_format esp_driver_gpio esp_driver_i2c esp_driver_spi
                                     esp_driver_usb_serial_jtag esp_driver_i2s esp_lcd esp_partition esp_pm esp_psram esp_timer nvs_flash esp_rom)

# The shared duplex codec resets channels even when already stopped. Scope the
# state-aware disable to that driver, without modifying managed components.
idf_component_get_property(codec_lib espressif__esp_codec_dev COMPONENT_LIB)
idf_component_get_property(codec_dir espressif__esp_codec_dev COMPONENT_DIR)
set_property(SOURCE "${codec_dir}/platform/audio_codec_data_i2s.c" TARGET_DIRECTORY ${codec_lib}
             APPEND PROPERTY COMPILE_DEFINITIONS "i2s_channel_disable=keypet_codec_stop")

if(NOT CONFIG_ESP_WIFI_ENABLED)
    # IDF 6.1.1's Wi-Fi-off stub declares a weak OS adapter object without including its definition on ESP32-S3.
    idf_component_get_property(wifi_lib esp_wifi COMPONENT_LIB)
    set_property(SOURCE "$ENV{IDF_PATH}/components/esp_wifi/remote/esp_wifi_remote.c" TARGET_DIRECTORY ${wifi_lib}
                 APPEND PROPERTY COMPILE_OPTIONS "-include;esp_private/wifi_os_adapter.h")
endif()
# the face renderer: its per-pixel loop in IRAM (FACE_HOT); no errno from the little libm it still calls
set_source_files_properties(../../ui/face.c PROPERTIES COMPILE_OPTIONS "-fno-math-errno;-O2"
                            COMPILE_DEFINITIONS "FACE_HOT=__attribute__((section(\".iram1.face\")))")

# the owner's own extras, kept out of the public repo (private/ is gitignored): the AITU mark on the badge
if(EXISTS ${CMAKE_CURRENT_LIST_DIR}/../../private/aitu_mark.c AND NOT DEFINED ENV{KEYPET_PUBLIC}) # the release is built without it
    target_sources(${COMPONENT_LIB} PRIVATE ${CMAKE_CURRENT_LIST_DIR}/../../private/aitu_mark.c)
    target_compile_definitions(${COMPONENT_LIB} PRIVATE KEYPET_AITU)
endif()
