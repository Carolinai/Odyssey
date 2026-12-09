# -*- coding: utf-8 -*-
r"""产物目录定位：脚本放哪儿，产物就写哪儿。

以前这些脚本把路径写死成 "analysis/xxx"、再 chdir 到仓库根 —— 只在这个仓库里能跑。
现在一律按**脚本自身所在目录**定位：把这一套 .py 拷到任意目录（例如 D:\WMS效益统计）
就自成一体，不用改代码、也不依赖仓库。想在别处留产物时设环境变量 WMS_DIR。
"""
import os

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.environ.get("WMS_DIR") or HERE


def p(name):
    """产物文件的绝对路径。"""
    return os.path.join(OUT, name)
