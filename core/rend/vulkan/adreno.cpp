/*
	Copyright 2024 flyinghead

	This file is part of Flycast.

	Flycast is free software: you can redistribute it and/or modify
	it under the terms of the GNU General Public License as published by
	the Free Software Foundation, either version 2 of the License, or
	(at your option) any later version.

	Flycast is distributed in the hope that it will be useful,
	but WITHOUT ANY WARRANTY; without even the implied warranty of
	MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
	GNU General Public License for more details.

	You should have received a copy of the GNU General Public License
	along with Flycast.  If not, see <https://www.gnu.org/licenses/>.
*/
#include "build.h"
#if defined(__ANDROID__) && !defined(LIBRETRO) && HOST_CPU == CPU_ARM64
#include "adreno.h"
#include <dlfcn.h>
#include <memory>
#include "cfg/option.h"
#include <adrenotools/driver.h>
#include "json.hpp"
using namespace nlohmann;
#include "archive/ZipArchive.h"
#include "oslib/directory.h"
#include "oslib/storage.h"
#include "stdclass.h"
#include "oslib/i18n.h"

std::string getNativeLibraryPath();
std::string getFilesPath();

const std::string DRIVER_PATH = "/gpu_driver/";
static void *libvulkanHandle;

static json loadDriverMeta(const std::string& directory = getFilesPath() + DRIVER_PATH)
{
	std::string fullPath = directory + "meta.json";
	FILE *f = nowide::fopen(fullPath.c_str(), "rt");
	if (f == nullptr) {
		WARN_LOG(RENDERER, "Can't open %s", fullPath.c_str());
		return json{};
	}
	std::string content(4096, '\0');
	size_t l = fread(content.data(), 1, content.size(), f);
	fclose(f);
	if (l <= 0) {
		WARN_LOG(RENDERER, "Can't read %s", fullPath.c_str());
		return json{};
	}
	content.resize(l);
	try {
		return json::parse(content);
	} catch (const json::exception& e) {
		WARN_LOG(COMMON, "Corrupted meta.json file: %s", e.what());
		return json{};
	}
}

static std::string getLibraryName()
{
	json v = loadDriverMeta();
	std::string name;
	try {
		v.at("libraryName").get_to(name);
	} catch (const json::exception& e) {
	}
	return name;
}

PFN_vkGetInstanceProcAddr loadVulkanDriver()
{
	// If the user has selected a custom driver, try to load it
	if (config::CustomGpuDriver)
	{
		std::string libName = getLibraryName();
		if (!libName.empty())
		{
			std::string driverPath = getFilesPath() + DRIVER_PATH;
			std::string tmpLibDir = getFilesPath() + "/tmp/";
			mkdir(tmpLibDir.c_str(), 0755);
			//std::string redirectDir = get_writable_data_path("");
			libvulkanHandle = adrenotools_open_libvulkan(
					RTLD_NOW | RTLD_LOCAL,
					ADRENOTOOLS_DRIVER_CUSTOM /* | ADRENOTOOLS_DRIVER_FILE_REDIRECT */,
					tmpLibDir.c_str(),
					getNativeLibraryPath().c_str(),
					driverPath.c_str(),
					libName.c_str(),
					nullptr, //redirectDir.c_str(),
					nullptr);
			if (libvulkanHandle != nullptr && dlsym(libvulkanHandle, "vkGetInstanceProcAddr") == nullptr) {
				WARN_LOG(RENDERER, "Custom Vulkan driver has no vkGetInstanceProcAddr; using system driver");
				dlclose(libvulkanHandle);
				libvulkanHandle = nullptr;
			}
			if (libvulkanHandle == nullptr) {
				char *error = dlerror();
				WARN_LOG(RENDERER, "Failed to load custom Vulkan driver %s%s: %s", driverPath.c_str(), libName.c_str(), error ? error : "");
			}
		}
	}
	if (libvulkanHandle == nullptr)
	{
		libvulkanHandle = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
		if (libvulkanHandle == nullptr)
		{
			char *error = dlerror();
			WARN_LOG(RENDERER, "Failed to load system Vulkan driver: %s", error ? error : "");
			return nullptr;
		}
	}

	return reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(libvulkanHandle, "vkGetInstanceProcAddr"));
}

void unloadVulkanDriver()
{
	if (libvulkanHandle != nullptr) {
		dlclose(libvulkanHandle);
		libvulkanHandle = nullptr;
	}
}

bool getCustomGpuDriverInfo(std::string& name, std::string& description, std::string& vendor, std::string& version)
{
	json j = loadDriverMeta();
	try {
		j.at("name").get_to(name);
	} catch (const json::exception& e) {
		return false;
	}
	try {
		j.at("description").get_to(description);
	} catch (const json::exception& e) {
		description = "";
	}
	try {
		j.at("vendor").get_to(vendor);
	} catch (const json::exception& e) {
		vendor = "";
	}
	try {
		j.at("driverVersion").get_to(version);
	} catch (const json::exception& e) {
		version = "";
	}

	return true;
}

// Driver packages contain files at the archive root. Never remove the active
// installation until extraction and metadata validation have both succeeded.
static void clearDriverDirectory(const std::string& path)
{
	DIR *dir = flycast::opendir(path.c_str());
	if (dir == nullptr)
		return;
	while (dirent *entry = flycast::readdir(dir)) {
		std::string name = entry->d_name;
		if (name != "." && name != "..")
			unlink((path + name).c_str());
	}
	flycast::closedir(dir);
	rmdir(path.c_str());
}

static bool isDriverFileName(const std::string& name)
{
	return !name.empty() && name != "." && name != ".." &&
		name.find('/') == std::string::npos && name.find('\\') == std::string::npos;
}

void uploadCustomGpuDriver(const std::string& zipPath)
{
	hostfs::File *zipf = hostfs::storage().openFile(zipPath, "r");
	if (zipf == nullptr)
		throw FlycastException(i18n::Ts("Can't open zip file"));
	ZipArchive archive;
	if (!archive.Open(zipf))
		throw FlycastException(i18n::Ts("Invalid zip file"));

	const std::string fullPath = getFilesPath() + DRIVER_PATH;
	const std::string staging = getFilesPath() + "/gpu_driver_staging/";
	const std::string backup = getFilesPath() + "/gpu_driver_backup/";
	clearDriverDirectory(staging);
	if (flycast::mkdir(staging.c_str(), 0755) != 0)
		throw FlycastException(i18n::Ts("Can't save files"));
	try {
		const auto fileCount = archive.getFileCount();
		if (fileCount <= 0)
			throw FlycastException(i18n::Ts("Invalid zip file"));
		for (size_t i = 0; i < static_cast<size_t>(fileCount); i++) {
			std::unique_ptr<ArchiveFile> afile(archive.OpenFileByIndex(i));
			if (afile == nullptr)
				throw FlycastException(i18n::Ts("Can't read zip"));
			std::string name = afile->getName();
			if (!isDriverFileName(name))
				throw FlycastException(i18n::Ts("Invalid zip file"));
			std::unique_ptr<FILE, decltype(&fclose)> f(fopen((staging + name).c_str(), "wb"), fclose);
			if (!f)
				throw FlycastException(i18n::Ts("Can't save files"));
			u8 buf[8_KB];
			size_t total = 0;
			while (true) {
				u32 len = afile->Read(buf, sizeof(buf));
				// ArchiveFile::Read is unsigned: libzip's -1 becomes UINT_MAX.
				if (len > sizeof(buf))
					throw FlycastException(i18n::Ts("Can't read zip"));
				if (len == 0)
					break;
				if (fwrite(buf, 1, len, f.get()) != len)
					throw FlycastException(i18n::Ts("Can't save files"));
				total += len;
			}
			if (total != afile->length())
				throw FlycastException(i18n::Ts("Can't read zip"));
			if (fclose(f.release()) != 0)
				throw FlycastException(i18n::Ts("Can't save files"));
		}
		json meta = loadDriverMeta(staging);
		std::string library;
		try {
			library = meta.at("libraryName").get<std::string>();
		} catch (const json::exception&) {
			throw FlycastException(i18n::Ts("Invalid zip file"));
		}
		if (!isDriverFileName(library) || !file_exists(staging + library))
			throw FlycastException(i18n::Ts("Invalid zip file"));
		clearDriverDirectory(backup);
		bool hadDriver = file_exists(fullPath);
		if (hadDriver && rename(fullPath.c_str(), backup.c_str()) != 0)
			throw FlycastException(i18n::Ts("Can't save files"));
		if (rename(staging.c_str(), fullPath.c_str()) != 0) {
			if (hadDriver && rename(backup.c_str(), fullPath.c_str()) != 0)
				WARN_LOG(RENDERER, "Could not restore driver; previous files retained in %s", backup.c_str());
			throw FlycastException(i18n::Ts("Can't save files"));
		}
		clearDriverDirectory(backup);
	} catch (...) {
		clearDriverDirectory(staging);
		throw;
	}
}

#endif // __ANDROID__ && !LIBRETRO && arm64
