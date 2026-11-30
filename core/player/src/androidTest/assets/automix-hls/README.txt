Generated 8-second 440 Hz test tone, stereo 44.1 kHz AAC, fragmented MP4 HLS.
No external audio or NAS data. Regenerate with FFmpeg:
ffmpeg -f lavfi -i sine=frequency=440:sample_rate=44100:duration=8 -ac 2 -c:a aac -b:a 64000 -f hls -hls_segment_type fmp4 -hls_time 2 -hls_playlist_type vod -hls_segment_filename segment-%02d.m4s index.m3u8
