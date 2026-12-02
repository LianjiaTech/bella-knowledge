package com.ke.bella.files.service.storage;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.apache.commons.codec.binary.Hex;
import org.apache.commons.codec.digest.DigestUtils;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;

import com.ke.bella.files.service.FileService;
import com.ke.bella.files.service.storage.config.LocalStorageConfig;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LocalStorageService implements StorageService {
    private static final int PART_DIGEST_LENGTH = 32;
    private final LocalStorageConfig config;

    public LocalStorageService(LocalStorageConfig config) {
        this.config = config;
        // 确保存储目录存在
        try {
            Files.createDirectories(Paths.get(config.getRootPath()));
        } catch (IOException e) {
            LOGGER.error("Failed to create storage directories", e);
            throw new RuntimeException("Failed to create storage directories", e);
        }
    }

    @Override
    public String putObject(String bucketName, String fileKey, String mimeType, File file, String filename, String charset) {
        try {
            // 构建目标路径：rootPath/bucketName/fileKey
            Path targetDir = Paths.get(config.getRootPath(), bucketName);
            Files.createDirectories(targetDir);

            Path targetPath = targetDir.resolve(fileKey);

            // 复制文件到目标路径
            FileUtils.copyFile(file, targetPath.toFile());

            // 保存文件元数据
            Path metadataPath = targetDir.resolve(fileKey + ".meta");
            String metadata = String.format("filename=%s\nmimeType=%s\ncharset=%s", filename, mimeType, charset);
            Files.write(metadataPath, metadata.getBytes(StandardCharsets.UTF_8));

            return fileKey;
        } catch (IOException e) {
            LOGGER.error("Failed to store file locally: {}", fileKey, e);
            throw new RuntimeException("Failed to store file locally", e);
        }
    }

    @Override
    public String putObjectFromStream(String bucketName, String fileKey, String mimeType, InputStream inputStream,
                                       long contentLength, String filename, String charset) {
        try {
            // 构建目标路径：rootPath/bucketName/fileKey
            Path targetDir = Paths.get(config.getRootPath(), bucketName);
            Files.createDirectories(targetDir);

            Path targetPath = targetDir.resolve(fileKey);

            // 使用Files.copy()直接从InputStream复制到文件
            // 这个方法会使用操作系统的零拷贝优化（如果支持）
            Files.copy(inputStream, targetPath, StandardCopyOption.REPLACE_EXISTING);

            // 保存文件元数据
            Path metadataPath = targetDir.resolve(fileKey + ".meta");
            String metadata = String.format("filename=%s\nmimeType=%s\ncharset=%s", filename, mimeType, charset);
            Files.write(metadataPath, metadata.getBytes(StandardCharsets.UTF_8));

            LOGGER.info("Successfully stored file from stream locally: {}/{}, size: {}KB",
                    bucketName, fileKey, contentLength / 1024);

            return fileKey;
        } catch (IOException e) {
            LOGGER.error("Failed to store file from stream locally: {}", fileKey, e);
            throw new RuntimeException("Failed to store file from stream locally", e);
        }
    }

    // 本地存储不支持url访问
    @Override
    public String getPresignedUrl(String bucketName, String fileKey, long expirationSeconds) {
        return "http://example.com/" + bucketName + "/" + fileKey;
    }

    @Override
    public String getPublicUrl(String bucketName, String fileKey) {
        return "http://example.com/" + bucketName + "/" + fileKey;
    }

    @Override
    public String getPreviewUrl(String bucketName, String fileKey, long expirationSeconds) {
        return "http://example.com/" + bucketName + "/" + fileKey;
    }

    @Override
    public FileService.InputStreamWithCharset getObjectInputStream(String bucketName, String fileKey) {
        try {
            Path filePath = Paths.get(config.getRootPath(), bucketName, fileKey);

            if(!Files.exists(filePath)) {
                LOGGER.warn("file not found: {}/{}", bucketName, fileKey);
                throw new IllegalArgumentException("object not found, file_key : " + fileKey);
            }

            Path metadataPath = filePath.resolveSibling(filePath.getFileName() + ".meta");

            String charset = null;
            if(Files.exists(metadataPath)) {
                String metadata = new String(Files.readAllBytes(metadataPath), StandardCharsets.UTF_8);
                for (String line : metadata.split("\n")) {
                    if(line.startsWith("charset=")) {
                        charset = line.substring("charset=".length()).trim();
                    }
                }
            }

            return new FileService.InputStreamWithCharset(Files.newInputStream(filePath), charset);
        } catch (IOException e) {
            LOGGER.error("failed to get input stream for file: {}/{}", bucketName, fileKey, e);
            throw new RuntimeException("failed to get input stream for file: " + fileKey, e);
        }
    }

    @Override
    public String createMultipartUpload(String bucketName, String fileKey, String mimeType, String filename, String charset) {
        String uploadId = UUID.randomUUID().toString();
        Path directory = multipartDirectory(bucketName, fileKey, uploadId);
        try {
            Files.createDirectories(directory);
            String metadata = String.format("filename=%s\nmimeType=%s\ncharset=%s", filename, mimeType, charset);
            Files.write(directory.resolve("metadata"), metadata.getBytes(StandardCharsets.UTF_8));
            return uploadId;
        } catch (IOException exception) {
            deleteMultipartDirectory(directory);
            throw new IllegalStateException("Failed to create local multipart upload " + uploadId, exception);
        }
    }

    @Override
    public String uploadPart(String bucketName, String fileKey, String uploadId, int partNumber, InputStream inputStream, long contentLength) {
        Path directory = multipartDirectory(bucketName, fileKey, uploadId);
        Path temporaryPart = null;
        try {
            temporaryPart = Files.createTempFile(directory, "upload-", ".tmp");
            MessageDigest digest = DigestUtils.getSha256Digest();
            try (OutputStream output = Files.newOutputStream(temporaryPart)) {
                output.write(new byte[PART_DIGEST_LENGTH]);
                if(IOUtils.copyLarge(new DigestInputStream(inputStream, digest), output) != contentLength) {
                    throw new IOException("Multipart part length does not match request");
                }
            }
            byte[] hash = digest.digest();
            try (RandomAccessFile part = new RandomAccessFile(temporaryPart.toFile(), "rw")) {
                part.write(hash);
            }
            Files.move(temporaryPart, partPath(directory, partNumber), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return Hex.encodeHexString(hash);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to store local multipart part " + partNumber, exception);
        } finally {
            deleteTemporaryFile(temporaryPart);
        }
    }

    @Override
    public List<StoragePart> listParts(String bucketName, String fileKey, String uploadId) {
        Path directory = multipartDirectory(bucketName, fileKey, uploadId);
        List<StoragePart> parts = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.part")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                int partNumber = Integer.parseInt(name.substring(0, name.length() - ".part".length()));
                try (RandomAccessFile part = new RandomAccessFile(file.toFile(), "r")) {
                    byte[] hash = new byte[PART_DIGEST_LENGTH];
                    part.readFully(hash);
                    parts.add(new StoragePart(partNumber, part.length() - PART_DIGEST_LENGTH, Hex.encodeHexString(hash)));
                }
            }
            return parts;
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to list local multipart parts " + uploadId, exception);
        }
    }

    @Override
    public void completeMultipartUpload(String bucketName, String fileKey, String uploadId, List<StoragePart> parts) {
        Path target = Paths.get(config.getRootPath(), bucketName, fileKey);
        Path directory = multipartDirectory(bucketName, fileKey, uploadId);
        Path combined = null;
        try {
            combined = Files.createTempFile(directory, "complete-", ".tmp");
            try (OutputStream output = Files.newOutputStream(combined)) {
                for (StoragePart part : parts) {
                    try (DataInputStream input = new DataInputStream(Files.newInputStream(partPath(directory, part.getPartNumber())))) {
                        byte[] hash = new byte[PART_DIGEST_LENGTH];
                        input.readFully(hash);
                        if(!Hex.encodeHexString(hash).equals(part.getEtag()) || IOUtils.copyLarge(input, output) != part.getSize()) {
                            throw new IOException("Multipart part changed: " + part.getPartNumber());
                        }
                    }
                }
            }
            Files.copy(directory.resolve("metadata"), target.resolveSibling(target.getFileName() + ".meta"), StandardCopyOption.REPLACE_EXISTING);
            Files.move(combined, target, StandardCopyOption.ATOMIC_MOVE);
            deleteMultipartDirectory(directory);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to complete local multipart upload " + uploadId, exception);
        } finally {
            deleteTemporaryFile(combined);
        }
    }

    @Override
    public void abortMultipartUpload(String bucketName, String fileKey, String uploadId) {
        deleteMultipartDirectory(multipartDirectory(bucketName, fileKey, uploadId));
    }

    private Path multipartDirectory(String bucketName, String fileKey, String uploadId) {
        Path target = Paths.get(config.getRootPath(), bucketName, fileKey);
        return target.resolveSibling("." + target.getFileName() + ".multipart").resolve(UUID.fromString(uploadId).toString());
    }

    private Path partPath(Path directory, int partNumber) {
        return directory.resolve(partNumber + ".part");
    }

    private void deleteTemporaryFile(Path path) {
        if(path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException exception) {
                LOGGER.warn("Failed to remove temporary multipart file {}", path, exception);
            }
        }
    }

    private void deleteMultipartDirectory(Path directory) {
        try {
            FileUtils.deleteDirectory(directory.toFile());
            Files.deleteIfExists(directory.getParent());
        } catch (IOException exception) {
            LOGGER.warn("Failed to clean up local multipart directory {}", directory, exception);
        }
    }

    @Override
    public boolean objectExists(String bucketName, String fileKey) {
        return Files.exists(Paths.get(config.getRootPath(), bucketName, fileKey));
    }

    @Override
    public long objectSize(String bucketName, String fileKey) {
        try {
            return Files.size(Paths.get(config.getRootPath(), bucketName, fileKey));
        } catch (IOException e) {
            LOGGER.error("Failed to read local object size: {}", fileKey, e);
            throw new RuntimeException("Failed to read local object size", e);
        }
    }

}
