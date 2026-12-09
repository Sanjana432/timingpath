# TimingPath

TimingPath traces the longest delay through a directed combinational circuit. Enter a clock period, inspect the critical path and slack at each gate, then change one gate delay and see whether a different path becomes critical. The Java engine serves the local dashboard and also runs from the command line.

## Run

From the project directory, use JDK 21.

```sh
javac --add-modules jdk.httpserver -d out Main.java
java --add-modules jdk.httpserver -cp out Main serve 8198
```

Open [the TimingPath dashboard](http://127.0.0.1:8198/). The service runs on loopback and uses the Java standard library.

## Try a timing fix

Save this circuit as UTF-8 `circuit.csv`. All gate and wire delays are in picoseconds.

```csv
node,src,5
node,short,7
node,verify,13
node,sink,6
edge,src,short,3
edge,short,sink,2
edge,src,verify,4
edge,verify,sink,3
```

1. Paste the circuit into the dashboard and set a 30 ps clock period.
2. Choose the `verify` gate and override its delay to 4 ps. Run the comparison.
3. Follow the baseline path `src → verify → sink`. Its 31 ps delay misses timing by 1 ps. The candidate's new critical path is `src → short → sink` at 23 ps, leaving 7 ps of slack.
4. Check the gate table to see which nodes determine the timing margin after the override.

The same comparison is available as JSON.

```sh
java --add-modules jdk.httpserver -cp out Main analyze circuit.csv 30 verify 4
java --add-modules jdk.httpserver -cp out Main demo
```

Use `analyze circuit.csv 30` to compare the circuit with itself.

## Timing model

Each input row declares a gate or a directed connection. Start gate identifiers with a lowercase ASCII letter and use up to 23 more lowercase letters, digits, or underscores. Blank lines and lines beginning with `#` are accepted. The graph must be acyclic, with up to 128 gates and 512 edges in 40 KB. The clock period accepts 1 to 1,000,000,000 ps, and the gate and wire delays accept zero through the same upper bound. Duplicate gates or edges, missing edge endpoints, and unknown override targets produce validation errors.

The engine visits gates in topological order to compute the latest output arrival. This includes the gate delay and the latest input arrival over its incoming wires. Starting from the clock period at every sink, a reverse pass computes the latest allowed output arrival at each gate. Slack is required arrival minus actual arrival. Negative slack means the gate misses its timing requirement.

TimingPath models one combinational delay graph and one clock period. Production static timing analysis also handles device timing libraries, multiple clock domains, setup and hold constraints, and physical effects. [OpenSTA timing graph and slack documentation](https://github.com/The-OpenROAD-Project/OpenSTA/blob/master/doc/StaApi.md)

## Checks

```sh
javac --add-modules jdk.httpserver -d out Main.java Smoke.java
java --add-modules jdk.httpserver -ea -cp out Smoke
node --check web/app.js
```

The tests exercise both the Java timing engine and the running HTTP service. They cover negative slack, a critical-path change, disconnected components, malformed circuits, and oversized requests.

[Engineering walkthrough](ENGINEERING.md) covers a reproducible comparison, the expected evidence, and the model boundary.
