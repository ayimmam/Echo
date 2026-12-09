"""Export a locally obtained MMS comparison candidate into the Android model contract."""
import argparse
import hashlib
import json
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("output", type=Path, help="Artifact directory containing the pilot/ subdirectory")
    args = parser.parse_args()

    import torch
    from transformers import AutoModelForAudioClassification

    model = AutoModelForAudioClassification.from_pretrained(
        args.checkpoint, local_files_only=True, attn_implementation="eager"
    ).eval()

    class Logits(torch.nn.Module):
        def forward(self, input_values):
            return model(input_values=input_values).logits

    wrapper = Logits()
    wrapper.model = model
    pilot = args.output / "pilot"
    pilot.mkdir(parents=True, exist_ok=True)
    onnx = pilot / "language.onnx"
    # Use a single-file runtime artifact. Export an appropriately sized model or quantize off-device.
    torch.onnx.export(wrapper, (torch.zeros(1, 64_000),), onnx, opset_version=17,
                      input_names=["input_values"], output_names=["logits"], dynamo=False)
    labels = [model.config.id2label[index] for index in range(model.config.num_labels)]
    labels = [{"amh": "am", "eng": "en"}.get(label, label) for label in labels]
    if not {"am", "en"} <= set(labels):
        raise ValueError("The checkpoint must contain Amharic and English labels.")
    with onnx.open("rb") as artifact:
        digest = hashlib.file_digest(artifact, "sha256").hexdigest()
    (pilot / "language.json").write_text(json.dumps({
        "schema": 1, "window_samples": 64_000, "sha256": digest, "labels": labels,
    }, indent=2) + "\n")


if __name__ == "__main__":
    main()
