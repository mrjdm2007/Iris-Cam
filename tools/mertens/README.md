Desktop test for the fusion core (no Android needed).

    python3 make_test_bracket.py            # writes data/f0..f2.png (three frames at -0.8, 0, +0.8 EV: synthetic backlit window, shifts, moving balls)
    kotlinc ../../app/src/main/java/com/example/videocam/MertensCore.kt ../../app/src/main/java/com/example/videocam/Perf.kt -d core.jar
    kotlinc MertensTest.kt -cp core.jar -include-runtime -d test.jar
    java -Xmx2g -cp test.jar:core.jar TestKt data 2 full     # args: folder, work-downscale factor, mode (full|raw|ident)

Writes out_<mode>.png (full size), prev_<mode>.png (working size), gain_<mode>.png and the ghost masks.
`raw` mode switches every enhancement off (including the reference bias and softened saturation weighting) and matches OpenCV `createMergeMertens(1,1,1)` to ~1.7/255 mean difference.
