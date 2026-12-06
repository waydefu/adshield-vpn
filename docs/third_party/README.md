# Third-party assets

| Asset | Source | License | Use |
|---|---|---|---|
| `res/font/manrope_light.ttf`, `res/font/manrope_semibold.ttf` | [Manrope](https://github.com/googlefonts/manrope) variable font from `google/fonts` `ofl/manrope/Manrope[wght].ttf` | SIL OFL 1.1 ([`res/raw/manrope_ofl.txt`](../../res/raw/manrope_ofl.txt), packaged in the APK); no Reserved Font Name | Static instances (wght 300 / 600) subset with fontTools: Light keeps Basic Latin, `·`, `—`, `kern`/`tnum` for display numerals; SemiBold keeps only `AdShield` for the wordmark. The name table (copyright + license) is kept in both files. |

Regenerate (fontTools 4.69):

```bash
python -m fontTools.varLib.instancer "Manrope[wght].ttf" wght=300 --static --update-name-table -o inst-light.ttf
python -m fontTools.subset inst-light.ttf --unicodes='U+0020-007E,U+00B7,U+2014' --layout-features='kern,tnum' --name-IDs='*' --name-languages='*' --no-hinting --output-file=manrope_light.ttf
python -m fontTools.varLib.instancer "Manrope[wght].ttf" wght=600 --static --update-name-table -o inst-semibold.ttf
python -m fontTools.subset inst-semibold.ttf --text='AdShield' --layout-features='kern' --name-IDs='*' --name-languages='*' --no-hinting --output-file=manrope_semibold.ttf
```
