    override fun onResume() {
        super.onResume()
        Phase2Integration.onResume(this)
    }

    override fun onPause() { super.onPause(); saveDelays() }
    override fun onDestroy() {
        setTorch(false); capturedFrames.forEach { it.recycle() }; capturedFrames.clear(); executor.shutdown()
        super.onDestroy()
    }
}
