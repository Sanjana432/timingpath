# Engineering walkthrough

## Reproduce the comparison

Use the [README setup](README.md) to start the bundled demo and run the checks.

Apply the forced delay change to the sample timing DAG and walk the longest path through each gate.

## Verify the result

The path changes from 72 ps to 78 ps against a 75 ps clock. Explain why negative slack gives the affected endpoint a violation.

## Explain the tradeoff

The graph uses fixed delays and an acyclic combinational model. Signoff adds clock uncertainty, multiple corners, cell slew, and constraints on false paths.
